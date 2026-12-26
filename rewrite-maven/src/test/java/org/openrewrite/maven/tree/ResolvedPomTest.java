/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.maven.tree;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.test.RewriteTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.maven.MavenCentralMirrorExtension.withMavenCentralMirror;

class ResolvedPomTest implements RewriteTest {

    @Test
    void resolveDependencyWithPlaceholderClassifier() {
        rewriteRun(
          pomXml(
            """
              <project>
                <groupId>org.example</groupId>
                <artifactId>foo-parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <properties>
                  <netty.version>4.1.101.Final</netty.version>
                  <netty-transport-native-epoll-classifier>linux-x86_64</netty-transport-native-epoll-classifier>
                </properties>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>io.netty</groupId>
                      <artifactId>netty-transport-native-epoll</artifactId>
                      <classifier>${netty-transport-native-epoll-classifier}</classifier>
                      <version>${netty.version}</version>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
              </project>
              """,
            spec -> spec.path("pom.xml")
          ),
          pomXml(
            """
              <project>
                <groupId>org.example</groupId>
                <artifactId>foo</artifactId>
                <version>1</version>
                <parent>
                  <groupId>org.example</groupId>
                  <artifactId>foo-parent</artifactId>
                  <version>1</version>
                </parent>
                <dependencies>
                  <dependency>
                    <groupId>io.netty</groupId>
                    <artifactId>netty-transport-native-epoll</artifactId>
                    <classifier>${netty-transport-native-epoll-classifier}</classifier>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.path("foo/pom.xml")
          ),
          pomXml(
            """
              <project>
                <groupId>org.example</groupId>
                <artifactId>bar</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>org.example</groupId>
                    <artifactId>foo</artifactId>
                    <version>1</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.path("bar/pom.xml")
          )
        );
    }

    @Test
    void projectVersion() {
        // Maven's interpolator rejects ${project.version} used as the project's own version
        // as a recursive expression cycle.
        assertThatThrownBy(() -> rewriteRun(
          pomXml(
            """
              <project>
                  <groupId>org.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>3.17.0</version>
                  <packaging>pom</packaging>
              </project>
              """
          ),
          mavenProject(
            "app",
            pomXml(
              """
                <project>
                    <groupId>org.example</groupId>
                    <artifactId>app</artifactId>
                    <version>${project.version}</version>
                    <parent>
                        <groupId>org.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>3.17.0</version>
                        <relativeParent>../pom.xml</relativeParent>
                    </parent>
                    <dependencies>
                        <dependency>
                            <groupId>org.apache.commons</groupId>
                            <artifactId>commons-lang3</artifactId>
                            <version>${project.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        )).isInstanceOf(MavenParsingException.class)
          .hasMessageContaining("Detected the following recursive expression cycle in 'project.version'");
    }

    @Test
    void dependencyWithCircularProjectVersionReference() {
        // Maven's interpolator fails fast on the recursive expression cycle
        assertThatThrownBy(() -> rewriteRun(
            pomXml(
              """
                <project>
                    <groupId>org.example</groupId>
                    <artifactId>app</artifactId>
                    <version>${project.version}</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.apache.commons</groupId>
                            <artifactId>commons-lang3</artifactId>
                            <version>${project.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        )
          .isInstanceOf(MavenParsingException.class)
          .hasMessageContaining("Detected the following recursive expression cycle in 'project.version'");
    }

    @Test
    void resolveExecutionsFromDifferentParents() {
        String grandFather = """
          <project>
            <modelVersion>4.0.0</modelVersion>
            <groupId>org.example</groupId>
            <artifactId>grandfather</artifactId>
            <version>1.0.0-SNAPSHOT</version>
            <packaging>pom</packaging>
            <modules>
              <module>father</module>
            </modules>
            <build>
              <pluginManagement>
                <plugins>
                  <plugin>
                    <artifactId>maven-enforcer-plugin</artifactId>
                    <dependencies>
                      <dependency>
                        <groupId>org.codehaus.mojo</groupId>
                        <artifactId>extra-enforcer-rules</artifactId>
                        <version>1.7.0</version>
                      </dependency>
                    </dependencies>
                    <executions>
                      <execution>
                        <id>grandfather-execution-id</id>
                        <goals>
                          <goal>enforce</goal>
                        </goals>
                        <configuration>
                          <rules>
                            <requireProperty>
                              <property>test</property>
                              <message>Missing maven property test</message>
                              <regex>.+</regex>
                              <regexMessage>Missing maven property test</regexMessage>
                            </requireProperty>
                            <requirePropertyDiverges>
                              <property>test</property>
                              <regex>SHOULD_BE_OVERRIDDEN</regex>
                            </requirePropertyDiverges>
                          </rules>
                        </configuration>
                      </execution>
                    </executions>
                  </plugin>
                </plugins>
              </pluginManagement>
            </build>
          </project>
          """;
        String father = """
          <project>
            <modelVersion>4.0.0</modelVersion>
            <parent>
              <groupId>org.example</groupId>
              <artifactId>grandfather</artifactId>
              <version>1.0.0-SNAPSHOT</version>
            </parent>
            <artifactId>father</artifactId>
            <packaging>pom</packaging>
            <modules>
              <module>child</module>
            </modules>
            <build>
              <pluginManagement>
                <plugins>
                  <plugin>
                    <artifactId>maven-enforcer-plugin</artifactId>
                    <executions>
                      <execution>
                        <id>father-execution-id</id>
                        <goals>
                          <goal>enforce</goal>
                        </goals>
                        <phase>process-sources</phase>
                        <configuration>
                          <rules>
                            <RestrictImports>
                              <reason>Avoid accidental usage of shaded symbols</reason>
                              <bannedImports>
                                <bannedImport>**.shaded.**</bannedImport>
                                <bannedImport>**.repackaged.**</bannedImport>
                                <bannedImport>**.vendor.**</bannedImport>
                              </bannedImports>
                            </RestrictImports>
                          </rules>
                        </configuration>
                      </execution>
                      <execution>
                        <id>grandfather-execution-id</id>
                        <goals>
                          <goal>clean</goal>
                        </goals>
                        <phase>override-by-father</phase>
                      </execution>
                    </executions>
                  </plugin>
                </plugins>
              </pluginManagement>
            </build>
          </project>
          """;
        String child = """
          <project>
            <modelVersion>4.0.0</modelVersion>
            <parent>
              <groupId>org.example</groupId>
              <artifactId>father</artifactId>
              <version>1.0.0-SNAPSHOT</version>
            </parent>
            <artifactId>child</artifactId>
          </project>
          """;
        rewriteRun(
          pomXml(grandFather, spec -> spec.path("pom.xml")),
          pomXml(father, spec -> spec.path("father/pom.xml")),
          pomXml(child, spec -> spec.path("father/child/pom.xml").afterRecipe(doc -> {
                List<Plugin> pluginManagement = doc.getMarkers().findFirst(MavenResolutionResult.class)
                  .orElseThrow().getPom().getPluginManagement();
                assertThat(pluginManagement).hasSize(1);
                Plugin plugin = pluginManagement.getFirst();
                assertThat(plugin).extracting(Plugin::getArtifactId).isEqualTo("maven-enforcer-plugin");
                var objectMapper = new ObjectMapper();
                assertThat(plugin.getExecutions())
                  .hasSize(2)
                  .containsExactlyInAnyOrder(
                    new Plugin.Execution(
                      "father-execution-id",
                      List.of("enforce"),
                      "process-sources",
                      null,
                      objectMapper.readTree(
                        //language=json
                        """
                          {
                              "rules": {
                                  "RestrictImports": {
                                      "reason": "Avoid accidental usage of shaded symbols",
                                      "bannedImports": {
                                          "bannedImport": [
                                              "**.shaded.**",
                                              "**.repackaged.**",
                                              "**.vendor.**"
                                          ]
                                      }
                                  }
                              }
                          }
                          """
                      )
                    ),
                    new Plugin.Execution(
                      "grandfather-execution-id",
                      // Goals merge preserving declaration order: child (dominant) goals before the parent's
                      List.of("clean", "enforce"),
                      "override-by-father",
                      null,
                      objectMapper.readTree(
                        //language=json
                        """
                          {
                              "rules": {
                                  "requireProperty": {
                                      "property": "test",
                                      "message": "Missing maven property test",
                                      "regex": ".+",
                                      "regexMessage": "Missing maven property test"
                                  },
                                  "requirePropertyDiverges": {
                                      "property": "test",
                                      "regex": "SHOULD_BE_OVERRIDDEN"
                                  }
                              }
                          }
                          """
                      )
                    )
                  );
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6391")
    @Test
    void propertyWithNullValue() {
        rewriteRun(
          pomXml(
            //language=pom
            """
              <project>
                  <groupId>org.example</groupId>
                  <artifactId>artifact</artifactId>
                  <version>${revision}${sha1}${changelist}</version>
                  <properties>
                      <revision>1.2.3</revision>
                      <changelist>-SNAPSHOT</changelist>
                      <sha1 />
                  </properties>
              </project>
              """,
            spec -> spec.afterRecipe(doc ->
              assertThat(doc.getMarkers().findFirst(MavenResolutionResult.class))
                .map(MavenResolutionResult::getPom)
                .map(ResolvedPom::getVersion)
                .contains("1.2.3-SNAPSHOT")
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6391")
    @Test
    void resolveParentWithPropertiesFromParent() {
        rewriteRun(
          pomXml(
            //language=pom
            """
              <project>
                  <groupId>org.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>${revision}${sha1}${changelist}</version>
                  <packaging>pom</packaging>
                  <properties>
                      <revision>1.2.3</revision>
                      <changelist>-SNAPSHOT</changelist>
                      <sha1 />
                  </properties>
            </project>
            """
          ),
          pomXml(
            //language=pom
            """
              <project>
                  <artifactId>child</artifactId>
                  <parent>
                      <groupId>org.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>${revision}${sha1}${changelist}</version>
                  </parent>
              </project>
              """,
            spec -> spec.path("child/pom.xml").afterRecipe(doc ->
              assertThat(doc.getMarkers().findFirst(MavenResolutionResult.class))
                .map(MavenResolutionResult::getPom)
                .map(ResolvedPom::getVersion)
                .contains("1.2.3-SNAPSHOT")
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4687")
    @Nested
    class TolerateMissingPom {
        // Resolution fails a resolved-graph jar dependency whose pom is missing, matching real
        // Maven, rather than synthesizing a stub pom from the sibling jar. The failure surfaces as a
        // ParseExceptionResult marker and the downloadError event still fires.

        @Language("xml")
        private static final String POM_WITH_DEPENDENCY = """
          <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>foo</groupId>
              <artifactId>bar</artifactId>
              <version>1.0-SNAPSHOT</version>
              <dependencies>
                  <dependency>
                      <groupId>com.some</groupId>
                      <artifactId>some-artifact</artifactId>
                      <version>1</version>
                  </dependency>
              </dependencies>
          </project>
          """;

        @TempDir
        Path localRepository;
        @TempDir
        Path localRepository2;

        @Test
        void singleRepositoryContainingJar() throws Exception {
            MavenRepository mavenLocal = createMavenRepository(localRepository, "local");
            createJarFile(localRepository);

            List<List<@Nullable Object>> downloadErrorArgs = new ArrayList<>();
            MavenExecutionContextView ctx = withMavenCentralMirror(MavenExecutionContextView.view(new InMemoryExecutionContext(Throwable::printStackTrace)));
            ctx.setRepositories(List.of(mavenLocal));
            ctx.setResolutionListener(new ResolutionEventListener() {
                @Override
                public void downloadError(GroupArtifactVersion gav, List<String> attemptedUris, @Nullable Pom containing) {
                    List<Object> list = new ArrayList<>();
                    list.add(gav);
                    list.add(attemptedUris);
                    list.add(containing);
                    downloadErrorArgs.add(list);
                }
            });
            rewriteRun(
              spec -> spec.executionContext(ctx),
              pomXml(POM_WITH_DEPENDENCY)
            );
            assertThat(downloadErrorArgs).hasSize(1);
            assertThat(downloadErrorArgs.get(0).get(2)).as("no containing POM").isNull();
        }

        @Test
        void twoRepositoriesSecondContainingJar() throws Exception {
            MavenRepository mavenLocal = createMavenRepository(localRepository, "local");
            MavenRepository mavenLocal2 = createMavenRepository(localRepository2, "local2");
            createJarFile(localRepository2);

            List<List<@Nullable Object>> downloadErrorArgs = new ArrayList<>();
            MavenExecutionContextView ctx = withMavenCentralMirror(MavenExecutionContextView.view(new InMemoryExecutionContext(Throwable::printStackTrace)));
            ctx.setRepositories(List.of(mavenLocal, mavenLocal2));
            ctx.setResolutionListener(new ResolutionEventListener() {
                @Override
                public void downloadError(GroupArtifactVersion gav, List<String> attemptedUris, @Nullable Pom containing) {
                    List<Object> list = new ArrayList<>();
                    list.add(gav);
                    list.add(attemptedUris);
                    list.add(containing);
                    downloadErrorArgs.add(list);
                }
            });
            rewriteRun(
              spec -> spec.executionContext(ctx),
              pomXml(POM_WITH_DEPENDENCY)
            );
            assertThat(downloadErrorArgs).hasSize(1);
            assertThat(downloadErrorArgs.get(0).get(2)).as("no containing POM").isNull();
        }

    }

    @Nested
    class DependencyManagement {

        @Issue("https://github.com/openrewrite/rewrite-maven-plugin/issues/862")
        @Test
        void resolveVersionFromParentDependencyManagement(@TempDir Path localRepository) throws Exception {
            MavenRepository mavenLocal = createMavenRepository(localRepository, "local");
            createJarFile(localRepository, "com.some", "some-artifact", "1");
            // Resolution fails a jar dependency whose pom is missing (matching real Maven), so publish one
            createPomFile(localRepository, "com.some", "some-artifact", "1");

            MavenExecutionContextView ctx = withMavenCentralMirror(MavenExecutionContextView.view(new InMemoryExecutionContext())
              .setRepositories(List.of(mavenLocal)));

            rewriteRun(
              spec -> spec.executionContext(ctx),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0.0-SNAPSHOT</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>lib</module>
                      <module>app</module>
                    </modules>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>com.some</groupId>
                          <artifactId>some-artifact</artifactId>
                          <version>1</version>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                  </project>
                  """
              ),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0-SNAPSHOT</version>
                    </parent>
                    <artifactId>lib</artifactId>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>com.some</groupId>
                                <artifactId>some-artifact</artifactId>
                                <scope>compile</scope>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                  </project>
                  """,
                spec -> spec.path("lib/pom.xml")
              ),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0-SNAPSHOT</version>
                    </parent>
                    <artifactId>app</artifactId>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>com.example</groupId>
                                <artifactId>lib</artifactId>
                                <version>1.0.0-SNAPSHOT</version>
                                <type>pom</type>
                                <scope>import</scope>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                    <dependencies>
                        <dependency>
                          <groupId>com.some</groupId>
                          <artifactId>some-artifact</artifactId>
                        </dependency>
                    </dependencies>
                  </project>
                  """,
                spec -> spec.path("app/pom.xml").afterRecipe(doc -> {
                    ResolvedPom pom = doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom();
                    String version = pom.getManagedVersion("com.some", "some-artifact", null, null);
                    // Assert that version is not null!
                    assertThat(version).isEqualTo("1");
                })
              )
            );
        }
    }

    @Test
    void ignoreScopeInDependencyManagement(@TempDir Path localRepository) throws Exception {
        MavenRepository mavenLocal = createMavenRepository(localRepository, "local");
        createJarFile(localRepository, "com.some", "some-artifact", "1");
        // Resolution fails a jar dependency whose pom is missing (matching real Maven), so publish one
        createPomFile(localRepository, "com.some", "some-artifact", "1");

        MavenExecutionContextView ctx = withMavenCentralMirror(MavenExecutionContextView.view(new InMemoryExecutionContext())
          .setRepositories(List.of(mavenLocal)));

        rewriteRun(
          spec -> spec.executionContext(ctx),
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>org.example</groupId>
                <artifactId>parent</artifactId>
                <version>1.0.0-SNAPSHOT</version>
                <packaging>pom</packaging>
                <dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.some</groupId>
                          <artifactId>some-artifact</artifactId>
                          <version>1</version>
                          <scope>test</scope>
                      </dependency>
                  </dependencies>
                </dependencyManagement>
              </project>
              """,
            spec -> spec.path("pom.xml")),
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <parent>
                  <groupId>org.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0-SNAPSHOT</version>
                  <relativePath>../pom.xml</relativePath>
                </parent>
                <artifactId>child</artifactId>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.some</groupId>
                            <artifactId>some-artifact</artifactId>
                            <version>1</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>com.some</groupId>
                    <artifactId>some-artifact</artifactId>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
              .afterRecipe(doc -> {
                  ResolvedPom pom = doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom();
                  assertThat(pom.getDependencyManagement()).hasSize(1);
              })
          )
        );
    }

    @Test
    void firstUniqueManagedDependencyWins() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>org.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0-SNAPSHOT</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson</groupId>
                              <artifactId>jackson-bom</artifactId>
                              <version>2.16.1</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                          <dependency>
                              <groupId>com.fasterxml.jackson</groupId>
                              <artifactId>jackson-bom</artifactId>
                              <version>2.18.1</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """,
            spec -> spec
              .afterRecipe(doc -> {
                  ResolvedPom pom = doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom();
                  assertThat(pom.getManagedVersion("com.fasterxml.jackson.core", "jackson-core", null, null)).isEqualTo("2.16.1");
              })
          )
        );
    }

    @Test
    void circularProjectVersionReference() {
        // Test case where a property is defined as project.version=${project.version}
        // This creates a circular reference when resolving ${project.version}
        rewriteRun(
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>org.example</groupId>
                <artifactId>parent-project</artifactId>
                <version>1.0.0-SNAPSHOT</version>
                <packaging>pom</packaging>
              </project>
              """,
            spec -> spec.path("pom.xml")
          ),
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <parent>
                  <groupId>org.example</groupId>
                  <artifactId>parent-project</artifactId>
                  <version>1.0.0-SNAPSHOT</version>
                  <relativePath>../pom.xml</relativePath>
                </parent>
                <artifactId>child-project</artifactId>
                <properties>
                  <!-- This creates a circular reference! -->
                  <project.version>${project.version}</project.version>
                </properties>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
              .afterRecipe(doc -> {
                  // This should not throw a StackOverflowError
                  ResolvedPom pom = doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom();
                  // When project.version property shadows the built-in one,
                  // it should still resolve to the actual version
                  String resolvedVersion = pom.getValue("${project.version}");
                  assertThat(resolvedVersion).isEqualTo("1.0.0-SNAPSHOT");
              })
          )
        );
    }

    @Test
    void circularProjectVersionInDependency() {
        // Test case where a property shadows project.version and is used in a dependency
        rewriteRun(
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>org.example</groupId>
                <artifactId>parent-project</artifactId>
                <version>1.0.0-SNAPSHOT</version>
                <packaging>pom</packaging>
              </project>
              """,
            spec -> spec.path("pom.xml")
          ),
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <parent>
                  <groupId>org.example</groupId>
                  <artifactId>parent-project</artifactId>
                  <version>1.0.0-SNAPSHOT</version>
                  <relativePath>../pom.xml</relativePath>
                </parent>
                <artifactId>child-project</artifactId>
                <properties>
                  <!-- This creates a circular reference! -->
                  <project.version>${project.version}</project.version>
                  <my.version>${project.version}</my.version>
                </properties>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>example-lib</artifactId>
                      <version>${my.version}</version>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
              .afterRecipe(doc -> {
                  // This should not throw a StackOverflowError during dependency resolution
                  ResolvedPom pom = doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom();
                  // The managed version should resolve correctly
                  String managedVersion = pom.getManagedVersion("com.example", "example-lib", null, null);
                  assertThat(managedVersion).isEqualTo("1.0.0-SNAPSHOT");
              })
          )
        );
    }

    private static void createJarFile(Path localRepository1) throws IOException {
        createJarFile(localRepository1, "com/some", "some-artifact", "1");
    }

    private static void createJarFile(Path localRepository, String groupId, String artifactId, String version) throws IOException {
        Path localJar = localRepository.resolve("%s/%s/%s/%s-%s.jar".formatted(
          groupId.replace('.', '/'), artifactId, version, artifactId, version));
        assertThat(localJar.getParent().toFile().mkdirs()).isTrue();
        Files.writeString(localJar, "some content not to be empty");
    }

    private static void createPomFile(Path localRepository, String groupId, String artifactId, String version) throws IOException {
        Path localPom = localRepository.resolve("%s/%s/%s/%s-%s.pom".formatted(
          groupId.replace('.', '/'), artifactId, version, artifactId, version));
        Files.createDirectories(localPom.getParent());
        Files.writeString(localPom,
          //language=xml
          """
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>%s</groupId>
                <artifactId>%s</artifactId>
                <version>%s</version>
            </project>
            """.formatted(groupId, artifactId, version));
    }

    @Test
    void siblingDependencyWithTgzPackagingAndSnapshot() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <groupId>org.example</groupId>
                  <artifactId>api-parent</artifactId>
                  <version>1.0.0-SNAPSHOT</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>api-definitions</module>
                      <module>api-codegen</module>
                  </modules>
              </project>
              """
          ),
          mavenProject(
            "api-definitions",
            pomXml("""
                <project>
                    <artifactId>api-definitions</artifactId>
                    <packaging>tgz</packaging>
                    <parent>
                        <groupId>org.example</groupId>
                        <artifactId>api-parent</artifactId>
                        <version>1.0.0-SNAPSHOT</version>
                        <relativePath>../pom.xml</relativePath>
                    </parent>
                </project>
                """,
              spec -> spec.path("api-definitions/pom.xml")
            )
          ),
          mavenProject(
            "api-codegen",
            pomXml("""
                <project>
                    <artifactId>api-codegen</artifactId>
                    <parent>
                        <groupId>org.example</groupId>
                        <artifactId>api-parent</artifactId>
                        <version>1.0.0-SNAPSHOT</version>
                        <relativePath>../pom.xml</relativePath>
                    </parent>
                    <dependencies>
                        <dependency>
                            <groupId>org.example</groupId>
                            <artifactId>api-definitions</artifactId>
                            <version>${project.version}</version>
                            <type>tgz</type>
                        </dependency>
                    </dependencies>
                </project>
                """,
              spec -> spec.path("api-codegen/pom.xml").afterRecipe(pom -> {
                  List<ResolvedDependency> deps = pom.getMarkers().findFirst(MavenResolutionResult.class)
                    .orElseThrow().getDependencies().get(Scope.Compile);
                  assertThat(deps).hasSize(1);
                  assertThat(deps.getFirst().getArtifactId()).isEqualTo("api-definitions");
                  assertThat(deps.getFirst().getVersion()).isEqualTo("1.0.0-SNAPSHOT");
                  assertThat(deps.getFirst().getType()).isEqualTo("tgz");
              })
            )
          )
        );
    }

    private static MavenRepository createMavenRepository(Path localRepository, String name) {
        return MavenRepository.builder()
          .id(name)
          .uri(localRepository.toUri().toString())
          .snapshots(false)
          .knownToExist(true)
          .build();
    }

    @Test
    void dependencyResolution() {
        // A minimal, fully synthetic dependency graph exercising every interesting case for scope-bucket
        // membership without a large, real-world transitive closure to enumerate:
        //   app -[compile]-> lib -[runtime]-> runtime-transitive   (a transitive dependency that is
        //                                                            "runtime" in its own pom, reached
        //                                                            beneath a "compile" root)
        //   app -[provided]-> provided-leaf   (a direct "provided" dependency also belongs on the
        //                                      compile and test classpaths, but not runtime)
        //   app -[runtime]->  runtime-leaf
        //   app -[test]->     test-leaf
        rewriteRun(
          pomXml("""
            <project>
              <groupId>com.example</groupId>
              <artifactId>app</artifactId>
              <version>1</version>
              <dependencies>
                <dependency>
                  <groupId>com.example</groupId>
                  <artifactId>lib</artifactId>
                  <version>1</version>
                </dependency>
                <dependency>
                  <groupId>com.example</groupId>
                  <artifactId>provided-leaf</artifactId>
                  <version>1</version>
                  <scope>provided</scope>
                </dependency>
                <dependency>
                  <groupId>com.example</groupId>
                  <artifactId>runtime-leaf</artifactId>
                  <version>1</version>
                  <scope>runtime</scope>
                </dependency>
                <dependency>
                  <groupId>com.example</groupId>
                  <artifactId>test-leaf</artifactId>
                  <version>1</version>
                  <scope>test</scope>
                </dependency>
              </dependencies>
            </project>
            """,
            spec -> spec.path("pom.xml").afterRecipe(pom -> {
                MavenResolutionResult resolution = pom.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
                assertThat(coordinates(resolution, Scope.Compile)).isEqualTo(Set.of(
                  "com.example:lib:1",
                  "com.example:provided-leaf:1"
                ));
                assertThat(coordinates(resolution, Scope.Provided)).isEqualTo(Set.of(
                  "com.example:provided-leaf:1"
                ));
                assertThat(coordinates(resolution, Scope.Runtime)).isEqualTo(Set.of(
                  "com.example:lib:1",
                  "com.example:runtime-leaf:1",
                  "com.example:runtime-transitive:1"
                ));
                assertThat(coordinates(resolution, Scope.Test)).isEqualTo(Set.of(
                  "com.example:lib:1",
                  "com.example:provided-leaf:1",
                  "com.example:runtime-leaf:1",
                  "com.example:runtime-transitive:1",
                  "com.example:test-leaf:1"
                ));
            })
          ),
          pomXml("""
            <project>
              <groupId>com.example</groupId>
              <artifactId>lib</artifactId>
              <version>1</version>
              <dependencies>
                <dependency>
                  <groupId>com.example</groupId>
                  <artifactId>runtime-transitive</artifactId>
                  <version>1</version>
                  <scope>runtime</scope>
                </dependency>
              </dependencies>
            </project>
            """,
            spec -> spec.path("lib/pom.xml")
          ),
          pomXml("""
            <project>
              <groupId>com.example</groupId>
              <artifactId>runtime-transitive</artifactId>
              <version>1</version>
            </project>
            """,
            spec -> spec.path("runtime-transitive/pom.xml")
          ),
          pomXml("""
            <project>
              <groupId>com.example</groupId>
              <artifactId>provided-leaf</artifactId>
              <version>1</version>
            </project>
            """,
            spec -> spec.path("provided-leaf/pom.xml")
          ),
          pomXml("""
            <project>
              <groupId>com.example</groupId>
              <artifactId>runtime-leaf</artifactId>
              <version>1</version>
            </project>
            """,
            spec -> spec.path("runtime-leaf/pom.xml")
          ),
          pomXml("""
            <project>
              <groupId>com.example</groupId>
              <artifactId>test-leaf</artifactId>
              <version>1</version>
            </project>
            """,
            spec -> spec.path("test-leaf/pom.xml")
          )
        );
    }

    private static Set<String> coordinates(MavenResolutionResult resolution, Scope scope) {
        return resolution.getDependencies().get(scope).stream()
          .map(d -> d.getGav().toString())
          .collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    void superPomAddsNoPluginManagementOrRepositories() {
        rewriteRun(
          pomXml(
            """
              <project>
                <groupId>org.example</groupId>
                <artifactId>app</artifactId>
                <version>1</version>
              </project>
              """,
            spec -> spec.afterRecipe(doc -> {
                ResolvedPom pom = doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom();
                assertThat(pom.getPluginManagement()).isEmpty();
                assertThat(pom.getRepositories()).isEmpty();
                assertThat(pom.getPluginRepositories()).isEmpty();
            })
          )
        );
    }

    @Test
    void inheritedPluginManagementKeepsItsPlaceholders() {
        rewriteRun(
          pomXml(
            """
              <project>
                <groupId>org.example</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <properties>
                  <surefire.version>3.5.4</surefire.version>
                </properties>
                <build>
                  <pluginManagement>
                    <plugins>
                      <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-surefire-plugin</artifactId>
                        <version>${surefire.version}</version>
                      </plugin>
                    </plugins>
                  </pluginManagement>
                </build>
              </project>
              """
          ),
          mavenProject("child",
            pomXml(
              """
                <project>
                  <parent>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
                </project>
                """,
              spec -> spec.afterRecipe(doc -> {
                  ResolvedPom pom = doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom();
                  assertThat(pom.getPluginManagement()).singleElement().satisfies(plugin -> {
                      assertThat(plugin.getArtifactId()).isEqualTo("maven-surefire-plugin");
                      assertThat(plugin.getVersion()).isEqualTo("${surefire.version}");
                      assertThat(pom.getValue(plugin.getVersion())).isEqualTo("3.5.4");
                  });
              })
            )
          )
        );
    }

    @Test
    void duplicateDeclarationsStayInRequestedDependencies() {
        rewriteRun(
          spec -> spec.parser(MavenParser.builder().skipDependencyResolution(true)),
          pomXml(
            """
              <project>
                <groupId>org.example</groupId>
                <artifactId>app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>junit</groupId>
                    <artifactId>junit</artifactId>
                    <version>4.13.2</version>
                  </dependency>
                  <dependency>
                    <groupId>junit</groupId>
                    <artifactId>junit</artifactId>
                    <version>4.13.2</version>
                    <scope>test</scope>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.afterRecipe(doc ->
              assertThat(doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
                .getPom().getRequestedDependencies())
                .extracting(Dependency::getScope)
                .containsExactly(null, "test"))
          )
        );
    }

    @Test
    void pluginWithoutGroupIdIsAMavenPlugin() {
        rewriteRun(
          pomXml(
            """
              <project>
                <groupId>org.example</groupId>
                <artifactId>app</artifactId>
                <version>1</version>
                <build>
                  <plugins>
                    <plugin>
                      <artifactId>maven-surefire-plugin</artifactId>
                    </plugin>
                  </plugins>
                </build>
              </project>
              """,
            spec -> spec.afterRecipe(doc ->
              assertThat(doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom().getPlugins())
                .singleElement()
                .extracting(Plugin::getGroupId)
                .isEqualTo("org.apache.maven.plugins"))
          )
        );
    }

    @ParameterizedTest
    @CsvSource({"Windows 11,true", "Linux,false"})
    void osProfileActivatesFromPinnedSystemProperties(String osName, boolean active) {
        MavenExecutionContextView ctx = MavenExecutionContextView.view(new InMemoryExecutionContext());
        ctx.setActivationSystemProperties(Map.of("os.name", osName, "os.arch", "amd64", "os.version", "10"));
        rewriteRun(
          spec -> spec.executionContext(ctx),
          pomXml(
            """
              <project>
                <groupId>org.example</groupId>
                <artifactId>app</artifactId>
                <version>1</version>
                <profiles>
                  <profile>
                    <id>windows</id>
                    <activation>
                      <os>
                        <family>windows</family>
                      </os>
                    </activation>
                    <properties>
                      <os.profile>windows</os.profile>
                    </properties>
                  </profile>
                </profiles>
              </project>
              """,
            spec -> spec.afterRecipe(doc ->
              assertThat(doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
                .getPom().getProperties().containsKey("os.profile"))
                .isEqualTo(active))
          )
        );
    }
}
