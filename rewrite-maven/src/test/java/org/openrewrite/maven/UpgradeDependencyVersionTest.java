/*
 * Copyright 2021 the original author or authors.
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

import com.google.common.collect.Lists;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.Parser;
import org.openrewrite.maven.http.OkHttpSender;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.ResolutionEventListener;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpec;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.maven.Assertions.pomXml;

@SuppressWarnings("DataFlowIssue")
class UpgradeDependencyVersionTest implements RewriteTest {

    @DocumentExample
    @Test
    void updateManagedDependencyVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.junit.jupiter", "junit-jupiter-api", "5.7.2", null,
            null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                              <version>5.6.2</version>
                              <scope>test</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                              <version>5.7.2</version>
                              <scope>test</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Test
    void forceUpgradeNonSemverVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2022.0.2", null,
            false, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.springframework.cloud</groupId>
                              <artifactId>spring-cloud-dependencies</artifactId>
                              <version>Camden.SR5</version>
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
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.springframework.cloud</groupId>
                              <artifactId>spring-cloud-dependencies</artifactId>
                              <version>2022.0.2</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          )
        );
    }

    @CsvSource(value = {"com.google.guava:guava", "*:*"}, delimiter = ':')
    @ParameterizedTest
    void upgradeVersion(String groupId, String artifactId) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion(groupId, artifactId, "latest.patch", null, null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>13.0</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>13.0.1</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void overrideManagedDependency() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "14.0", "", true, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>13.0</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            SourceSpec::skip
          ),
          mavenProject("my-child",
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany</groupId>
                    <artifactId>my-child</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                    <project>
                        <parent>
                            <groupId>com.mycompany</groupId>
                            <artifactId>my-parent</artifactId>
                            <version>1</version>
                        </parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-child</artifactId>
                        <version>1</version>
                        <dependencies>
                            <dependency>
                                <groupId>com.google.guava</groupId>
                                <artifactId>guava</artifactId>
                                <version>14.0</version>
                            </dependency>
                        </dependencies>
                    </project>
                """
            )
          )
        );
    }

    @Test
    void doesNotClobberDirectLatestWithSpecificVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0-jre", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>latest</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void doesNotClobberManagedLatestWithSpecificVersion() {
        // Maven keeps a managed `latest` literal in the effective model, so the recipe replaces it
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0-jre", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>latest</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>29.0-jre</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void doesNotClobberManagedSpecificWithLowerSpecificVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0-jre", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>30.0-jre</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/739")
    @Test
    void upgradeVersionWithGroupIdAndArtifactIdDefinedAsProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.quarkus", "quarkus-universe-bom", "1.13.7.Final", null,
            null, null)),
          pomXml(
            """
              <project>
                  <groupId>org.openrewrite.example</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <quarkus.platform.artifact-id>quarkus-universe-bom</quarkus.platform.artifact-id>
                      <quarkus.platform.group-id>io.quarkus</quarkus.platform.group-id>
                      <quarkus.platform.version>1.11.7.Final</quarkus.platform.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>${quarkus.platform.group-id}</groupId>
                              <artifactId>${quarkus.platform.artifact-id}</artifactId>
                              <version>${quarkus.platform.version}</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>org.openrewrite.example</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <quarkus.platform.artifact-id>quarkus-universe-bom</quarkus.platform.artifact-id>
                      <quarkus.platform.group-id>io.quarkus</quarkus.platform.group-id>
                      <quarkus.platform.version>1.13.7.Final</quarkus.platform.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>${quarkus.platform.group-id}</groupId>
                              <artifactId>${quarkus.platform.artifact-id}</artifactId>
                              <version>${quarkus.platform.version}</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8145")
    @Test
    void changeDependencyThenUpgradeManagedVersionInParentOfMultiModule() {
        rewriteRun(
          spec -> spec.recipes(
            // Phase 1: rename javax -> jakarta (EE9 migration)
            new ChangeDependencyGroupIdAndArtifactId(
              "javax.servlet", "javax.servlet-api",
              "jakarta.servlet", "jakarta.servlet-api",
              "5.0.x", null),
            // Phase 2: bump jakarta EE9 -> EE10, which must upgrade the parent's managed version
            new UpgradeDependencyVersion(
              "jakarta.servlet", "jakarta.servlet-api",
              "6.0.x", null, null, null)
          ),
          mavenProject("parent",
            pomXml(
              """
                <project>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0-SNAPSHOT</version>
                    <packaging>pom</packaging>
                    <modules>
                        <module>child</module>
                    </modules>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>javax.servlet</groupId>
                                <artifactId>javax.servlet-api</artifactId>
                                <version>4.0.0</version>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                </project>
                """,
              """
                <project>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0-SNAPSHOT</version>
                    <packaging>pom</packaging>
                    <modules>
                        <module>child</module>
                    </modules>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>jakarta.servlet</groupId>
                                <artifactId>jakarta.servlet-api</artifactId>
                                <version>6.0.0</version>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                </project>
                """
            ),
            // The child inherits the version from the parent, so it must remain version-less
            mavenProject("child",
              pomXml(
                """
                  <project>
                      <parent>
                          <groupId>com.example</groupId>
                          <artifactId>parent</artifactId>
                          <version>1.0-SNAPSHOT</version>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                          <dependency>
                              <groupId>javax.servlet</groupId>
                              <artifactId>javax.servlet-api</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """,
                """
                  <project>
                      <parent>
                          <groupId>com.example</groupId>
                          <artifactId>parent</artifactId>
                          <version>1.0-SNAPSHOT</version>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                          <dependency>
                              <groupId>jakarta.servlet</groupId>
                              <artifactId>jakarta.servlet-api</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            )
          )
        );
    }

    @Test
    void upgradeVersionSuccessively() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("com.google.guava", "*", "28.x", "-jre", null, null),
            new UpgradeDependencyVersion("com.google.guava", "*", "29.x", "-jre", null, null)
          ),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>27.0-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>29.0-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeVersionToRelease() {
        rewriteRun(
          spec -> spec.recipe(
            new UpgradeDependencyVersion("org.springframework.boot", "spring-boot", "3.1.x", null, null, null)
          ),
          //language=xml
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                  <spring-boot.version>3.0.5</spring-boot.version>
                </properties>
                <dependencies>
                  <dependency>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot</artifactId>
                    <version>${spring-boot.version}</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.after(actual ->
              assertThat(actual)
                .containsPattern("<spring-boot.version>3.1.\\d+</spring-boot.version>")
                .actual()
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/565")
    @Test
    void propertiesInDependencyGroupIdAndArtifactId() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "*", "latest.patch", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <dependency.group-id>com.google.guava</dependency.group-id>
                      <dependency.artifact-id>guava</dependency.artifact-id>
                      <dependency.version>13.0</dependency.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>${dependency.group-id}</groupId>
                          <artifactId>${dependency.artifact-id}</artifactId>
                          <version>${dependency.version}</version>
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
                      <dependency.group-id>com.google.guava</dependency.group-id>
                      <dependency.artifact-id>guava</dependency.artifact-id>
                      <dependency.version>13.0.1</dependency.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>${dependency.group-id}</groupId>
                          <artifactId>${dependency.artifact-id}</artifactId>
                          <version>${dependency.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void retainReleaseOrLatestIfUsed() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.projectlombok", "lombok", "1.18.*", null, null, null)),
          //language=xml
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>org.projectlombok</groupId>
                    <artifactId>lombok</artifactId>
                    <version>RELEASE</version>
                  </dependency>
                  <dependency>
                    <groupId>org.projectlombok</groupId>
                    <artifactId>lombok</artifactId>
                    <version>LATEST</version>
                    <scope>test</scope>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeGuava() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "*", "25-28", "-android", null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>25.0-android</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>28.0-android</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.parent.version}", "${current.version}"})
    void doNotDowngradePluginDependencyWithNestedVersionProperty(String currentVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.openrewrite.recipe", "rewrite-spring", "5.0.5", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>parent</artifactId>
                  <version>5.0.6</version>
                  <packaging>pom</packaging>
              </project>
              """,
            SourceSpec::skip
          ),
          mavenProject("child",
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>parent</artifactId>
                        <version>5.0.6</version>
                    </parent>
                    <artifactId>child</artifactId>
                    <properties>
                        <current.version>5.0.6</current.version>
                        <dependency.version>%s</dependency.version>
                    </properties>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.openrewrite.maven</groupId>
                                <artifactId>rewrite-maven-plugin</artifactId>
                                <version>5.4.1</version>
                                <dependencies>
                                    <dependency>
                                        <groupId>org.openrewrite.recipe</groupId>
                                        <artifactId>rewrite-spring</artifactId>
                                        <version>${dependency.version}</version>
                                    </dependency>
                                </dependencies>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """.formatted(currentVersion)
            )
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.parent.version}", "${current.version}"})
    void upgradePluginDependencyWithNestedVersionProperty(String currentVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.openrewrite.recipe", "rewrite-spring", "5.0.6", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>parent</artifactId>
                  <version>5.0.5</version>
                  <packaging>pom</packaging>
              </project>
              """,
            SourceSpec::skip
          ),
          mavenProject("child",
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>parent</artifactId>
                        <version>5.0.5</version>
                    </parent>
                    <artifactId>child</artifactId>
                    <properties>
                        <current.version>5.0.5</current.version>
                        <dependency.version>%s</dependency.version>
                    </properties>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.openrewrite.maven</groupId>
                                <artifactId>rewrite-maven-plugin</artifactId>
                                <version>5.4.1</version>
                                <dependencies>
                                    <dependency>
                                        <groupId>org.openrewrite.recipe</groupId>
                                        <artifactId>rewrite-spring</artifactId>
                                        <version>${dependency.version}</version>
                                    </dependency>
                                </dependencies>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """.formatted(currentVersion),
              spec -> spec.after(actual -> {
                  assertThat(actual).contains("<version>5.0.5</version>")
                    .contains("<current.version>5.0.5</current.version>")
                    .contains("<dependency.version>5.0.6</dependency.version>");
                  return actual;
              })
            )
          )
        );
    }

    @Test
    void upgradePluginDependencies() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.openrewrite.recipe", "rewrite-spring", "5.0.6", "", null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <build>
                  <plugins>
                    <plugin>
                      <groupId>org.openrewrite.maven</groupId>
                      <artifactId>rewrite-maven-plugin</artifactId>
                      <version>5.4.1</version>
                      <dependencies>
                        <dependency>
                          <groupId>org.openrewrite.recipe</groupId>
                          <artifactId>rewrite-spring</artifactId>
                          <version>5.0.5</version>
                        </dependency>
                      </dependencies>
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
                      <groupId>org.openrewrite.maven</groupId>
                      <artifactId>rewrite-maven-plugin</artifactId>
                      <version>5.4.1</version>
                      <dependencies>
                        <dependency>
                          <groupId>org.openrewrite.recipe</groupId>
                          <artifactId>rewrite-spring</artifactId>
                          <version>5.0.6</version>
                        </dependency>
                      </dependencies>
                    </plugin>
                  </plugins>
                </build>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeAnnotationProcessors() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.mapstruct", "mapstruct*", "1.6.x", null, null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                    <dependency>
                        <groupId>org.mapstruct</groupId>
                        <artifactId>mapstruct</artifactId>
                        <version>1.4.1.Final</version>
                    </dependency>
                </dependencies>
                <build>
                  <plugins>
                    <plugin>
                      <groupId>org.apache.maven.plugins</groupId>
                      <artifactId>maven-compiler-plugin</artifactId>
                      <version>3.8.1</version>
                      <configuration>
                        <annotationProcessorPaths>
                          <path>
                            <groupId>org.mapstruct</groupId>
                            <artifactId>mapstruct-processor</artifactId>
                            <version>1.4.1.Final</version>
                          </path>
                        </annotationProcessorPaths>
                      </configuration>
                    </plugin>
                  </plugins>
                </build>
              </project>
              """,
            spec -> spec.after(actual ->
              assertThat(actual)
                .doesNotContain("1.4.1.Final")
                .containsPattern("<version>1.6.\\d+(.\\d+)?</version>")
                .actual())
          )
        );
    }

    @Test
    void upgradeAnnotationProcessorsVersionProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.mapstruct", "mapstruct*", "1.6.x", null, null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                    <org.mapstruct.version>1.4.1.Final</org.mapstruct.version>
                </properties>
                <build>
                  <plugins>
                    <plugin>
                      <groupId>org.apache.maven.plugins</groupId>
                      <artifactId>maven-compiler-plugin</artifactId>
                      <version>3.8.1</version>
                      <configuration>
                        <annotationProcessorPaths>
                          <path>
                            <groupId>org.mapstruct</groupId>
                            <artifactId>mapstruct-processor</artifactId>
                            <version>${org.mapstruct.version}</version>
                          </path>
                        </annotationProcessorPaths>
                      </configuration>
                    </plugin>
                  </plugins>
                </build>
              </project>
              """,
            spec -> spec.after(actual ->
              assertThat(actual)
                .doesNotContain("1.4.1.Final")
                .containsPattern("<org.mapstruct.version>1.6.\\d+(.\\d+)?</org.mapstruct.version>")
                .actual())
          )
        );
    }

    @Test
    void upgradePluginDependenciesOnProperty() {
        rewriteRun(
          // Using latest.patch to validate the version property resolution, since it's needed for matching the valid patch.
          spec -> spec.recipe(new UpgradeDependencyVersion("org.openrewrite.recipe", "rewrite-spring", "latest.patch", "", null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                    <rewrite-spring.version>4.33.0</rewrite-spring.version>
                </properties>
                <build>
                  <plugins>
                    <plugin>
                      <groupId>org.openrewrite.maven</groupId>
                      <artifactId>rewrite-maven-plugin</artifactId>
                      <version>5.4.1</version>
                      <dependencies>
                        <dependency>
                          <groupId>org.openrewrite.recipe</groupId>
                          <artifactId>rewrite-spring</artifactId>
                          <version>${rewrite-spring.version}</version>
                        </dependency>
                      </dependencies>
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
                <properties>
                    <rewrite-spring.version>4.33.2</rewrite-spring.version>
                </properties>
                <build>
                  <plugins>
                    <plugin>
                      <groupId>org.openrewrite.maven</groupId>
                      <artifactId>rewrite-maven-plugin</artifactId>
                      <version>5.4.1</version>
                      <dependencies>
                        <dependency>
                          <groupId>org.openrewrite.recipe</groupId>
                          <artifactId>rewrite-spring</artifactId>
                          <version>${rewrite-spring.version}</version>
                        </dependency>
                      </dependencies>
                    </plugin>
                  </plugins>
                </build>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1334")
    @Test
    void upgradeGuavaWithExplicitBlankVersionPattern() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "*", "latest.release", "", null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>22.0</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>23.0</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeManagedInParent() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "*", "25-28", "-jre", false, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                      <guava.version>25.0-jre</guava.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>${guava.version}</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                      <guava.version>28.0-jre</guava.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>${guava.version}</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          ),
          mavenProject("my-app-server",
            pomXml(
              """
                    <project>
                        <parent>
                            <groupId>com.mycompany.app</groupId>
                            <artifactId>my-app</artifactId>
                            <version>1</version>
                        </parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>my-app-server</artifactId>
                        <version>1</version>
                        <dependencies>
                            <dependency>
                                <groupId>com.google.guava</groupId>
                                <artifactId>guava</artifactId>
                            </dependency>
                        </dependencies>
                    </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/891")
    @Test
    void upgradeDependencyOnlyTargetsSpecificDependencyProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "*", "25-28", "-jre", null, null)),
          pomXml(
            """
              <project>
                  <groupId>org.openrewrite.example</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <guava.version>25.0-jre</guava.version>
                      <spring.version>5.3.9</spring.version>
                      <spring.artifact-id>spring-jdbc</spring.artifact-id>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>${guava.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>org.springframework</groupId>
                          <artifactId>${spring.artifact-id}</artifactId>
                          <version>${spring.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <groupId>org.openrewrite.example</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <guava.version>28.0-jre</guava.version>
                      <spring.version>5.3.9</spring.version>
                      <spring.artifact-id>spring-jdbc</spring.artifact-id>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>${guava.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>org.springframework</groupId>
                          <artifactId>${spring.artifact-id}</artifactId>
                          <version>${spring.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void doNotUpgradeSharedPropertyWhenNewVersionMissingForOtherConsumer() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null, true, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <jackson.version>2.10.5</jackson.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-annotations</artifactId>
                          <version>${jackson.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
                          <version>${jackson.version}</version>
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
                      <jackson.version>2.10.5</jackson.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-annotations</artifactId>
                          <version>2.21</version>
                      </dependency>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
                          <version>${jackson.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeSharedPropertyWhenNewVersionExistsForOtherConsumer() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.15.2", null, true, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <jackson.version>2.10.5</jackson.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-annotations</artifactId>
                          <version>${jackson.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
                          <version>${jackson.version}</version>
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
                      <jackson.version>2.15.2</jackson.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-annotations</artifactId>
                          <version>${jackson.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
                          <version>${jackson.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void doNotUpgradeSharedPluginDependencyPropertyWhenNewVersionMissingForOtherConsumer() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <jackson.version>2.10.5</jackson.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
                          <version>${jackson.version}</version>
                      </dependency>
                  </dependencies>
                  <build>
                      <plugins>
                          <plugin>
                              <groupId>org.openrewrite.maven</groupId>
                              <artifactId>rewrite-maven-plugin</artifactId>
                              <version>5.4.1</version>
                              <dependencies>
                                  <dependency>
                                      <groupId>com.fasterxml.jackson.core</groupId>
                                      <artifactId>jackson-annotations</artifactId>
                                      <version>${jackson.version}</version>
                                  </dependency>
                              </dependencies>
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
                  <properties>
                      <jackson.version>2.10.5</jackson.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
                          <version>${jackson.version}</version>
                      </dependency>
                  </dependencies>
                  <build>
                      <plugins>
                          <plugin>
                              <groupId>org.openrewrite.maven</groupId>
                              <artifactId>rewrite-maven-plugin</artifactId>
                              <version>5.4.1</version>
                              <dependencies>
                                  <dependency>
                                      <groupId>com.fasterxml.jackson.core</groupId>
                                      <artifactId>jackson-annotations</artifactId>
                                      <version>2.21</version>
                                  </dependency>
                              </dependencies>
                          </plugin>
                      </plugins>
                  </build>
              </project>
              """
          )
        );
    }

    @Test
    void doNotUpgradeSharedManagedPropertyWhenNewVersionMissingForOtherConsumer() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <jackson.version>2.10.5</jackson.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-annotations</artifactId>
                              <version>${jackson.version}</version>
                          </dependency>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-core</artifactId>
                              <version>${jackson.version}</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-annotations</artifactId>
                      </dependency>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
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
                      <jackson.version>2.10.5</jackson.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-annotations</artifactId>
                              <version>2.21</version>
                          </dependency>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-core</artifactId>
                              <version>${jackson.version}</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-annotations</artifactId>
                      </dependency>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void doNotUpgradeSharedParentPropertyWhenNewVersionMissingForOtherModule() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null, true, null)),
          mavenProject("parent",
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                    <packaging>pom</packaging>
                    <properties>
                        <jackson.version>2.10.5</jackson.version>
                    </properties>
                    <modules>
                        <module>module-a</module>
                        <module>module-b</module>
                    </modules>
                </project>
                """
            ),
            mavenProject("module-a",
              pomXml(
                """
                  <project>
                      <parent>
                          <groupId>com.mycompany.app</groupId>
                          <artifactId>parent</artifactId>
                          <version>1</version>
                      </parent>
                      <artifactId>module-a</artifactId>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-annotations</artifactId>
                              <version>${jackson.version}</version>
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
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-annotations</artifactId>
                              <version>2.21</version>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            ),
            mavenProject("module-b",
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
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-core</artifactId>
                              <version>${jackson.version}</version>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            )
          )
        );
    }

    @Test
    void upgradeSharedPropertyNameDeclaredSeparatelyPerModule() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null, true, null)),
          mavenProject("module-a",
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>module-a</artifactId>
                    <version>1</version>
                    <properties>
                        <jackson.version>2.10.5</jackson.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-annotations</artifactId>
                            <version>${jackson.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>module-a</artifactId>
                    <version>1</version>
                    <properties>
                        <jackson.version>2.21</jackson.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-annotations</artifactId>
                            <version>${jackson.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          ),
          mavenProject("module-b",
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>module-b</artifactId>
                    <version>1</version>
                    <properties>
                        <jackson.version>2.10.5</jackson.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-core</artifactId>
                            <version>${jackson.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4193")
    @Test
    void upgradeVersionDefinedViaPropertyInLocalParent() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "14.0", "", false, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                    <guava.version>13.0</guava.version>
                    <junit.version>4.13.2</junit.version>
                  </properties>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                    <guava.version>14.0</guava.version>
                    <junit.version>4.13.2</junit.version>
                  </properties>
              </project>
              """
          ),
          mavenProject("my-child",
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany</groupId>
                    <artifactId>my-child</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>${guava.version}</version>
                        </dependency>
                        <dependency>
                            <groupId>junit</groupId>
                            <artifactId>junit</artifactId>
                            <version>${junit.version}</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void overrideManagedVersionDoesNotShadowPropertyOwnedByLocalParent() {
        // The parent owns both the managed version and the property behind it, so bumping the property
        // there fixes every module. Adding an override to the child as well leaves two places to
        // maintain, and pins the child if the parent later moves.
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "14.0", "", true, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                    <guava.version>13.0</guava.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>${guava.version}</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                    <guava.version>14.0</guava.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>${guava.version}</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          ),
          mavenProject("my-child",
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <artifactId>my-child</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void upgradeVersionDefinedViaImplicitPropertyInDependencyManagementBom() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.flywaydb", "flyway-core", "10.15.0", "", true, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                      </dependency>
                  </dependencies>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.springframework.boot</groupId>
                              <artifactId>spring-boot-dependencies</artifactId>
                              <version>3.3.0</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                          <version>10.15.0</version>
                      </dependency>
                  </dependencies>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.springframework.boot</groupId>
                              <artifactId>spring-boot-dependencies</artifactId>
                              <version>3.3.0</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          )
        );
    }


    @Test
    void upgradeVersionDefinedViaExplicitPropertyInDependencyManagement() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.projectlombok", "lombok", "1.18.30", "", true, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <properties>
                      <lombok.version>1.18.22</lombok.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>org.projectlombok</groupId>
                          <artifactId>lombok</artifactId>
                      </dependency>
                  </dependencies>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                          <groupId>org.projectlombok</groupId>
                          <artifactId>lombok</artifactId>
                          <version>${lombok.version}</version>
                      </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <properties>
                      <lombok.version>1.18.30</lombok.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>org.projectlombok</groupId>
                          <artifactId>lombok</artifactId>
                      </dependency>
                  </dependencies>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                          <groupId>org.projectlombok</groupId>
                          <artifactId>lombok</artifactId>
                          <version>${lombok.version}</version>
                      </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4193")
    @Test
    void upgradeVersionDefinedViaImplicitPropertyInRemoteParent() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.flywaydb", "flyway-core", "10.15.0", "", true, null)),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <properties>
                      <flyway.version>10.15.0</flyway.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void upgradesExistingParentOverridePropertyInSamePom() {
        // Child pom redeclares a parent-managed version property below the managed value.
        // overrideManagedVersion=true should bump that local property rather than leaving it orphaned
        // (or adding a redundant explicit <version> that RemoveRedundantDependencyVersions would strip).
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.flywaydb", "flyway-core", "10.15.0", "", true, null)),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <properties>
                      <flyway.version>10.10.0</flyway.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <properties>
                      <flyway.version>10.15.0</flyway.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4193")
    @Test
    void upgradeVersionDefinedViaExplicitPropertyInRemoteParent() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.flywaydb", "flyway-core", "10.15.0", "", true, null)),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                          <version>${flyway.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-child</artifactId>
                  <version>1</version>
                  <properties>
                      <flyway.version>10.15.0</flyway.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                          <version>${flyway.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4193")
    @Test
    void upgradeVersionDefinedViaNestedExplicitPropertyInRemoteParent() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.flywaydb", "flyway-core", "10.15.0", "", true, null)),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
              </project>
              """
          ),
          mavenProject("my-child",
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany</groupId>
                    <artifactId>my-child</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.flywaydb</groupId>
                            <artifactId>flyway-core</artifactId>
                            <version>${flyway.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany</groupId>
                    <artifactId>my-child</artifactId>
                    <version>1</version>
                    <properties>
                        <flyway.version>10.15.0</flyway.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.flywaydb</groupId>
                            <artifactId>flyway-core</artifactId>
                            <version>${flyway.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6945")
    @Test
    void upgradeVersionDefinedViaImplicitPropertyInRemoteParentOfLocalParent_withoutRelativePath() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.flywaydb", "flyway-core", "10.15.0", "", true, null)),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                      <flyway.version>10.15.0</flyway.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>org.flywaydb</groupId>
                          <artifactId>flyway-core</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          ),
          mavenProject("my-child",
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany</groupId>
                    <artifactId>my-child</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.flywaydb</groupId>
                            <artifactId>flyway-core</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void upgradeVersionDefinedViaImplicitPropertyInRemoteParentOfLocalParent_withRelativePath() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.flywaydb", "flyway-core", "10.15.0", "", true, null)),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>3.3.0</version>
                  </parent>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
              </project>
              """
          ),
          mavenProject("my-child",
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                        <relativePath>..</relativePath>
                    </parent>
                    <groupId>com.mycompany</groupId>
                    <artifactId>my-child</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.flywaydb</groupId>
                            <artifactId>flyway-core</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                        <relativePath>..</relativePath>
                    </parent>
                    <groupId>com.mycompany</groupId>
                    <artifactId>my-child</artifactId>
                    <version>1</version>
                    <properties>
                        <flyway.version>10.15.0</flyway.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.flywaydb</groupId>
                            <artifactId>flyway-core</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void upgradeBomImport() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.micronaut", "micronaut-bom", "3.0.0-M5", null, null, null)),
          pomXml(
            """
              <project>
                <groupId>org.openrewrite.example</groupId>
                <artifactId>my-app-server</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>io.micronaut</groupId>
                      <artifactId>micronaut-bom</artifactId>
                      <version>2.5.10</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
              </project>
              """,
            """
              <project>
                <groupId>org.openrewrite.example</groupId>
                <artifactId>my-app-server</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>io.micronaut</groupId>
                      <artifactId>micronaut-bom</artifactId>
                      <version>3.0.0-M5</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeBomImportThroughPropertyRemovesVersionTheUpgradedBomManages() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.camunda.bpm", "*", "7.24.x", null, null, null)),
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.acme</groupId>
                  <artifactId>orders</artifactId>
                  <version>1.0.0</version>
                  <properties>
                      <camunda.version>7.17.0</camunda.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.camunda.bpm</groupId>
                              <artifactId>camunda-bom</artifactId>
                              <version>${camunda.version}</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>org.camunda.bpm</groupId>
                          <artifactId>camunda-engine-spring-6</artifactId>
                          <version>7.24.0</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.acme</groupId>
                  <artifactId>orders</artifactId>
                  <version>1.0.0</version>
                  <properties>
                      <camunda.version>7.24.0</camunda.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.camunda.bpm</groupId>
                              <artifactId>camunda-bom</artifactId>
                              <version>${camunda.version}</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>org.camunda.bpm</groupId>
                          <artifactId>camunda-engine-spring-6</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeBomImportRemovesOnlyVersionsTheUpgradedBomManages() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson", "jackson-bom", "2.16.0", null, null, null)),
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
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
                              <groupId>commons-pool</groupId>
                              <artifactId>commons-pool</artifactId>
                              <version>1.6</version>
                          </dependency>
                          <dependency>
                              <groupId>org.apache.commons</groupId>
                              <artifactId>commons-lang3</artifactId>
                              <version>3.12.0</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <build>
                      <pluginManagement>
                          <plugins>
                              <plugin>
                                  <groupId>org.apache.maven.plugins</groupId>
                                  <artifactId>maven-compiler-plugin</artifactId>
                                  <version>3.11.0</version>
                              </plugin>
                          </plugins>
                      </pluginManagement>
                  </build>
              </project>
              """
          ),
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson</groupId>
                              <artifactId>jackson-bom</artifactId>
                              <version>2.15.0</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                          <dependency>
                              <groupId>commons-pool</groupId>
                              <artifactId>commons-pool</artifactId>
                              <version>1.6</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-databind</artifactId>
                          <version>2.16.0</version>
                      </dependency>
                      <dependency>
                          <groupId>org.apache.commons</groupId>
                          <artifactId>commons-lang3</artifactId>
                          <version>3.12.0</version>
                      </dependency>
                  </dependencies>
                  <build>
                      <pluginManagement>
                          <plugins>
                              <plugin>
                                  <groupId>org.apache.maven.plugins</groupId>
                                  <artifactId>maven-compiler-plugin</artifactId>
                                  <version>3.11.0</version>
                              </plugin>
                          </plugins>
                      </pluginManagement>
                  </build>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson</groupId>
                              <artifactId>jackson-bom</artifactId>
                              <version>2.16.0</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                          <dependency>
                              <groupId>commons-pool</groupId>
                              <artifactId>commons-pool</artifactId>
                              <version>1.6</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-databind</artifactId>
                      </dependency>
                      <dependency>
                          <groupId>org.apache.commons</groupId>
                          <artifactId>commons-lang3</artifactId>
                          <version>3.12.0</version>
                      </dependency>
                  </dependencies>
                  <build>
                      <pluginManagement>
                          <plugins>
                              <plugin>
                                  <groupId>org.apache.maven.plugins</groupId>
                                  <artifactId>maven-compiler-plugin</artifactId>
                                  <version>3.11.0</version>
                              </plugin>
                          </plugins>
                      </pluginManagement>
                  </build>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    @Test
    void upgradeAllManagedDependenciesToPatchReleases() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>org.openrewrite.example</groupId>
                  <artifactId>my-app-server</artifactId>
                  <version>1</version>
                  <properties>
                      <micronaut.version>2.5.10</micronaut.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>io.micronaut</groupId>
                              <artifactId>micronaut-bom</artifactId>
                              <version>${micronaut.version}</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                          <dependency>
                              <groupId>javax.servlet</groupId>
                              <artifactId>javax.servlet-api</artifactId>
                              <version>4.0.0</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>org.openrewrite.example</groupId>
                  <artifactId>my-app-server</artifactId>
                  <version>1</version>
                  <properties>
                      <micronaut.version>2.5.13</micronaut.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>io.micronaut</groupId>
                              <artifactId>micronaut-bom</artifactId>
                              <version>${micronaut.version}</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                          <dependency>
                              <groupId>javax.servlet</groupId>
                              <artifactId>javax.servlet-api</artifactId>
                              <version>4.0.1</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeAllDependenciesToPatchReleases() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>org.openrewrite.example</groupId>
                  <artifactId>my-app-server</artifactId>
                  <version>1</version>
                  <properties>
                      <guava.version>28.0-jre</guava.version>
                      <spring.version>5.3.4</spring.version>
                      <spring.artifact-id>spring-jdbc</spring.artifact-id>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>${guava.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>org.springframework</groupId>
                          <artifactId>${spring.artifact-id}</artifactId>
                          <version>${spring.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-core</artifactId>
                          <version>2.8.10</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            spec -> spec.after(after -> {
                Matcher matcher = Pattern.compile("<spring\\.version>(.+)</spring\\.version>").matcher(after);
                assertTrue(matcher.find());
                String springVersion = matcher.group(1);
                assertNotEquals("5.3.4", springVersion);
                return """
                  <project>
                      <groupId>org.openrewrite.example</groupId>
                      <artifactId>my-app-server</artifactId>
                      <version>1</version>
                      <properties>
                          <guava.version>28.0-jre</guava.version>
                          <spring.version>%s</spring.version>
                          <spring.artifact-id>spring-jdbc</spring.artifact-id>
                      </properties>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>${guava.version}</version>
                          </dependency>
                          <dependency>
                              <groupId>org.springframework</groupId>
                              <artifactId>${spring.artifact-id}</artifactId>
                              <version>${spring.version}</version>
                          </dependency>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-core</artifactId>
                              <version>2.8.11</version>
                          </dependency>
                      </dependencies>
                  </project>
                  """.formatted(springVersion);
            })
          )
        );
    }

    @Test
    void dependencyManagementResolvedFromProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.micronaut", "micronaut-bom", "3.0.0-M5", null, null, null)),
          pomXml(
            """
              <project>
                <groupId>org.openrewrite</groupId>
                <artifactId>my-app-server</artifactId>
                <version>1.0.0</version>
                <properties>
                  <micronaut.version>2.5.11</micronaut.version>
                </properties>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>io.micronaut</groupId>
                      <artifactId>micronaut-bom</artifactId>
                      <version>${micronaut.version}</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
              </project>
              """,
            """
              <project>
                <groupId>org.openrewrite</groupId>
                <artifactId>my-app-server</artifactId>
                <version>1.0.0</version>
                <properties>
                  <micronaut.version>3.0.0-M5</micronaut.version>
                </properties>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>io.micronaut</groupId>
                      <artifactId>micronaut-bom</artifactId>
                      <version>${micronaut.version}</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4166")
    @ParameterizedTest
    @ValueSource(strings = {"3.0.12.RELEASE", "=3.0.12.RELEASE"})
    void upgradeToExactVersion(String version) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.thymeleaf", "thymeleaf-spring5", version, null,
            null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>org.thymeleaf</groupId>
                          <artifactId>thymeleaf-spring5</artifactId>
                          <version>3.0.8.RELEASE</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>org.thymeleaf</groupId>
                          <artifactId>thymeleaf-spring5</artifactId>
                          <version>3.0.12.RELEASE</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1248")
    @Test
    void updateWithExactVersionRange() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("junit", "junit", "4.13", null, false, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>junit</groupId>
                    <artifactId>junit</artifactId>
                    <version>[4.11]</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>junit</groupId>
                    <artifactId>junit</artifactId>
                    <version>4.13</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void deriveFromNexus() throws IOException {
        try (MockWebServer repository = directoryListingRepository()) {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null, null, null))
                .executionContext(directoryListingContext(repository))
                .recipeExecutionContext(directoryListingContext(repository)),
              pomXml(
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
                      <version>1</version>
                      <dependencyManagement>
                          <dependencies>
                              <dependency>
                                  <groupId>net.sourceforge.saxon</groupId>
                                  <artifactId>saxon</artifactId>
                                  <version>9.1.0.8</version>
                              </dependency>
                          </dependencies>
                      </dependencyManagement>
                  </project>
                  """
              )
            );
            assertThat(repository.getRequestCount()).isGreaterThanOrEqualTo(2);
        }
    }

    @Test
    void deriveFromNexusUpgrade() throws IOException {
        try (MockWebServer repository = directoryListingRepository()) {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null, null, null))
                .executionContext(directoryListingContext(repository))
                .recipeExecutionContext(directoryListingContext(repository)),
              pomXml(
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
                      <version>1</version>
                      <dependencyManagement>
                          <dependencies>
                              <dependency>
                                  <groupId>net.sourceforge.orbroker</groupId>
                                  <artifactId>orbroker</artifactId>
                                  <version>2.0.3</version>
                              </dependency>
                          </dependencies>
                      </dependencyManagement>
                  </project>
                  """,
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
                      <version>1</version>
                      <dependencyManagement>
                          <dependencies>
                              <dependency>
                                  <groupId>net.sourceforge.orbroker</groupId>
                                  <artifactId>orbroker</artifactId>
                                  <version>2.0.4</version>
                              </dependency>
                          </dependencies>
                      </dependencyManagement>
                  </project>
                  """
              )
            );
            assertThat(repository.getRequestCount()).isGreaterThanOrEqualTo(2);
        }
    }

    @Test
    void noManagedVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>net.sourceforge.orbroker</groupId>
                              <artifactId>orbroker</artifactId>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Test
    void badManagedVersion() throws IOException {
        try (MockWebServer repository = directoryListingRepository()) {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null, null, null))
                .executionContext(directoryListingContext(repository))
                .recipeExecutionContext(directoryListingContext(repository)),
              pomXml(
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
                      <version>1</version>
                      <dependencyManagement>
                          <dependencies>
                              <dependency>
                                  <groupId>net.sourceforge.orbroker</groupId>
                                  <artifactId>orbroker</artifactId>
                                  <version>blah</version>
                              </dependency>
                          </dependencies>
                      </dependencyManagement>
                  </project>
                  """
              )
            );
        }
    }

    // Deliberately omit maven-metadata.xml so these tests exercise the HTTP directory-listing fallback.
    // Artifact mirrors need not serve Central's HTML listings, so serve the historical fixtures locally.
    private static MockWebServer directoryListingRepository() throws IOException {
        MockWebServer repository = new MockWebServer();
        repository.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if ("/net/sourceforge/orbroker/orbroker/".equals(request.getPath())) {
                    return new MockResponse().setBody("""
                      <html><body>
                      <a href="../">../</a>
                      <a href="2.0.3/">2.0.3/</a>
                      <a href="2.0.4/">2.0.4/</a>
                      </body></html>
                      """);
                }
                if ("/net/sourceforge/saxon/saxon/".equals(request.getPath())) {
                    return new MockResponse().setBody("""
                      <html><body>
                      <a href="../">../</a>
                      <a href="9.1.0.8/">9.1.0.8/</a>
                      <a href="9.2.0.0/">9.2.0.0/</a>
                      </body></html>
                      """);
                }
                Matcher pom = Pattern.compile("/net/sourceforge/(\\w+)/\\w+/([\\d.]+)/.*\\.pom").matcher(String.valueOf(request.getPath()));
                if (pom.matches()) {
                    return new MockResponse().setBody("""
                      <project>
                          <modelVersion>4.0.0</modelVersion>
                          <groupId>net.sourceforge.%1$s</groupId>
                          <artifactId>%1$s</artifactId>
                          <version>%2$s</version>
                      </project>
                      """.formatted(pom.group(1), pom.group(2)));
                }
                return new MockResponse().setResponseCode(404);
            }
        });
        repository.start();
        return repository;
    }

    private static MavenExecutionContextView directoryListingContext(MockWebServer repository) {
        String uri = repository.url("/").toString();
        return MavenExecutionContextView.view(new InMemoryExecutionContext())
          .setAddCentralRepository(false)
          .setRepositories(singletonList(MavenRepository.builder()
            .id("directory-listing-fixture")
            .uri(uri)
            .knownToExist(true)
            .build()));
    }

    @Test
    void removesRedundantExplicitVersionsMatchingOldImport() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.junit", "junit-bom", "5.9.1", null, true, null)),
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>org.junit</groupId>
                      <artifactId>junit-bom</artifactId>
                      <version>5.9.0</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.junit.jupiter</groupId>
                    <artifactId>junit-jupiter-api</artifactId>
                    <version>5.9.0</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>org.junit</groupId>
                      <artifactId>junit-bom</artifactId>
                      <version>5.9.1</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.junit.jupiter</groupId>
                    <artifactId>junit-jupiter-api</artifactId>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void removesRedundantExplicitVersionsMatchingNewImport() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.junit", "junit-bom", "5.9.1", null, true, null)),
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>org.junit</groupId>
                      <artifactId>junit-bom</artifactId>
                      <version>5.9.0</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.junit.jupiter</groupId>
                    <artifactId>junit-jupiter-api</artifactId>
                    <version>5.9.1</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>org.junit</groupId>
                      <artifactId>junit-bom</artifactId>
                      <version>5.9.1</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.junit.jupiter</groupId>
                    <artifactId>junit-jupiter-api</artifactId>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void keepsRedundantExplicitVersionsNotMatchingOldOrNewImport() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.junit", "junit-bom", "5.9.1", null, true, null)),
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>org.junit</groupId>
                      <artifactId>junit-bom</artifactId>
                      <version>5.9.0</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.junit.jupiter</groupId>
                    <artifactId>junit-jupiter-api</artifactId>
                    <version>5.8.0</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>org.junit</groupId>
                      <artifactId>junit-bom</artifactId>
                      <version>5.9.1</version>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.junit.jupiter</groupId>
                    <artifactId>junit-jupiter-api</artifactId>
                    <version>5.8.0</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2418")
    @Nested
    class RetainVersions {
        @Test
        void retainDependencyUsedOnlyInChildOfBomImporter() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies",
                "4.2.0-RC1", null, true, singletonList("org.codehaus.janino:*"))),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>child</module>
                    </modules>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.boot</groupId>
                          <artifactId>spring-boot-dependencies</artifactId>
                          <version>4.1.0</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                  </project>
                  """,
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>child</module>
                    </modules>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.codehaus.janino</groupId>
                          <artifactId>janino</artifactId>
                          <version>3.1.12</version>
                        </dependency>
                        <dependency>
                          <groupId>org.springframework.boot</groupId>
                          <artifactId>spring-boot-dependencies</artifactId>
                          <version>4.2.0-RC1</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                  </project>
                  """,
                spec -> spec.afterRecipe(pom -> {
                    var result = pom.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
                    assertThat(result.getPom().getManagedVersion("org.codehaus.janino", "janino", null, null))
                      .isEqualTo("3.1.12");
                    assertThat(result.getModules()).singleElement().satisfies(module ->
                      assertThat(module.findDependencies("org.codehaus.janino", "janino", null))
                        .isNotEmpty().allSatisfy(dependency -> assertThat(dependency.getVersion()).isEqualTo("3.1.12")));
                })
              ),
              mavenProject("child",
                pomXml(
                  """
                    <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                        <groupId>org.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0</version>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                        <dependency>
                          <groupId>org.codehaus.janino</groupId>
                          <artifactId>janino</artifactId>
                        </dependency>
                      </dependencies>
                    </project>
                    """
                )
              )
            );
        }

        @Test
        void retainedVersionIsNotPinnedTwiceInTheBomImporter() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies",
                "4.2.0-RC1", null, true, singletonList("org.codehaus.janino:*"))),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>child</module>
                    </modules>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.boot</groupId>
                          <artifactId>spring-boot-dependencies</artifactId>
                          <version>4.1.0</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.codehaus.janino</groupId>
                        <artifactId>janino</artifactId>
                      </dependency>
                    </dependencies>
                  </project>
                  """,
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>child</module>
                    </modules>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.codehaus.janino</groupId>
                          <artifactId>janino</artifactId>
                          <version>3.1.12</version>
                        </dependency>
                        <dependency>
                          <groupId>org.springframework.boot</groupId>
                          <artifactId>spring-boot-dependencies</artifactId>
                          <version>4.2.0-RC1</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.codehaus.janino</groupId>
                        <artifactId>janino</artifactId>
                      </dependency>
                    </dependencies>
                  </project>
                  """
              ),
              mavenProject("child",
                pomXml(
                  """
                    <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                        <groupId>org.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0</version>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                        <dependency>
                          <groupId>org.codehaus.janino</groupId>
                          <artifactId>janino</artifactId>
                        </dependency>
                      </dependencies>
                    </project>
                    """
                )
              )
            );
        }

        @Test
        void retainedVersionIsPinnedOnTheDependencyWhenAProfileAlreadyManagesIt() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies",
                "4.2.0-RC1", null, true, singletonList("org.codehaus.janino:*"))),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>child</module>
                    </modules>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.boot</groupId>
                          <artifactId>spring-boot-dependencies</artifactId>
                          <version>4.1.0</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.codehaus.janino</groupId>
                        <artifactId>janino</artifactId>
                      </dependency>
                    </dependencies>
                    <profiles>
                      <profile>
                        <id>tests</id>
                        <dependencyManagement>
                          <dependencies>
                            <dependency>
                              <groupId>org.codehaus.janino</groupId>
                              <artifactId>janino</artifactId>
                              <version>3.1.12</version>
                              <classifier>tests</classifier>
                            </dependency>
                          </dependencies>
                        </dependencyManagement>
                      </profile>
                    </profiles>
                  </project>
                  """,
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>child</module>
                    </modules>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.boot</groupId>
                          <artifactId>spring-boot-dependencies</artifactId>
                          <version>4.2.0-RC1</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.codehaus.janino</groupId>
                        <artifactId>janino</artifactId>
                        <version>3.1.12</version>
                      </dependency>
                    </dependencies>
                    <profiles>
                      <profile>
                        <id>tests</id>
                        <dependencyManagement>
                          <dependencies>
                            <dependency>
                              <groupId>org.codehaus.janino</groupId>
                              <artifactId>janino</artifactId>
                              <version>3.1.12</version>
                              <classifier>tests</classifier>
                            </dependency>
                          </dependencies>
                        </dependencyManagement>
                      </profile>
                    </profiles>
                  </project>
                  """
              ),
              mavenProject("child",
                pomXml(
                  """
                    <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                        <groupId>org.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0</version>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                        <dependency>
                          <groupId>org.codehaus.janino</groupId>
                          <artifactId>janino</artifactId>
                        </dependency>
                      </dependencies>
                    </project>
                    """
                )
              )
            );
        }

        @Test
        void retainedVersionReplacesTheExplicitVersionOfTheBomImportersDependency() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies",
                "4.2.0-RC1", null, true, singletonList("org.codehaus.janino:janino:3.1.10"))),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>child</module>
                    </modules>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.boot</groupId>
                          <artifactId>spring-boot-dependencies</artifactId>
                          <version>4.1.0</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.codehaus.janino</groupId>
                        <artifactId>janino</artifactId>
                        <version>3.1.12</version>
                      </dependency>
                    </dependencies>
                  </project>
                  """,
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>child</module>
                    </modules>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.codehaus.janino</groupId>
                          <artifactId>janino</artifactId>
                          <version>3.1.10</version>
                        </dependency>
                        <dependency>
                          <groupId>org.springframework.boot</groupId>
                          <artifactId>spring-boot-dependencies</artifactId>
                          <version>4.2.0-RC1</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.codehaus.janino</groupId>
                        <artifactId>janino</artifactId>
                        <version>3.1.10</version>
                      </dependency>
                    </dependencies>
                  </project>
                  """
              ),
              mavenProject("child",
                pomXml(
                  """
                    <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                        <groupId>org.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0</version>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                        <dependency>
                          <groupId>org.codehaus.janino</groupId>
                          <artifactId>janino</artifactId>
                        </dependency>
                      </dependencies>
                    </project>
                    """
                )
              )
            );
        }

        @DocumentExample
        @Test
        void dependencyWithExplicitVersionRemovedFromDepMgmt() {
            rewriteRun(spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-config-dependencies", "3.1.4", null, true, singletonList("com.jcraft:jsch"))),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-config-dependencies</artifactId>
                          <version>3.1.2</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.jcraft</groupId>
                        <artifactId>jsch</artifactId>
                        <version>0.1.55</version>
                      </dependency>
                    </dependencies>
                  </project>
                  """,
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-config-dependencies</artifactId>
                          <version>3.1.4</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.jcraft</groupId>
                        <artifactId>jsch</artifactId>
                        <version>0.1.55</version>
                      </dependency>
                    </dependencies>
                  </project>
                  """
              )
            );
        }

        @Test
        void dependencyWithoutExplicitVersionRemovedFromDepMgmt() {
            rewriteRun(spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-config-dependencies", "3.1.4", null, true, singletonList("com.jcraft:jsch"))),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-config-dependencies</artifactId>
                          <version>3.1.2</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.jcraft</groupId>
                        <artifactId>jsch</artifactId>
                      </dependency>
                    </dependencies>
                  </project>
                  """,
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-config-dependencies</artifactId>
                          <version>3.1.4</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.jcraft</groupId>
                        <artifactId>jsch</artifactId>
                        <version>0.1.55</version>
                      </dependency>
                    </dependencies>
                  </project>
                  """
              )
            );
        }

        @Test
        void dependencyWithoutExplicitVersionRemovedFromDepMgmtRetainSpecificVersion() {
            rewriteRun(spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-config-dependencies", "3.1.4", null, true, singletonList("com.jcraft:jsch:0.1.50"))),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-config-dependencies</artifactId>
                          <version>3.1.2</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.jcraft</groupId>
                        <artifactId>jsch</artifactId>
                      </dependency>
                    </dependencies>
                  </project>
                  """,
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-config-dependencies</artifactId>
                          <version>3.1.4</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.jcraft</groupId>
                        <artifactId>jsch</artifactId>
                        <version>0.1.50</version>
                      </dependency>
                    </dependencies>
                  </project>
                  """
              )
            );
        }

        @Test
        void multipleRetainVersions() {
            rewriteRun(spec -> spec.recipe(
                new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2021.0.5", null,
                  true,
                  Lists.newArrayList("com.jcraft:jsch", "org.springframework.cloud:spring-cloud-schema-registry-*:1.1.1"))),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-dependencies</artifactId>
                          <version>2020.0.1</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.jcraft</groupId>
                        <artifactId>jsch</artifactId>
                      </dependency>
                      <dependency>
                        <groupId>org.springframework.cloud</groupId>
                        <artifactId>spring-cloud-schema-registry-core</artifactId>
                      </dependency>
                    </dependencies>
                  </project>
                  """,
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-dependencies</artifactId>
                          <version>2021.0.5</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.jcraft</groupId>
                        <artifactId>jsch</artifactId>
                        <version>0.1.55</version>
                      </dependency>
                      <dependency>
                        <groupId>org.springframework.cloud</groupId>
                        <artifactId>spring-cloud-schema-registry-core</artifactId>
                        <version>1.1.1</version>
                      </dependency>
                    </dependencies>
                  </project>
                  """
              )
            );
        }

        @Test
        void retainVersionWithoutArtifactIdFailsValidation() {
            assertThat(new UpgradeDependencyVersion("*", "jackson*", "latest.patch", null, null,
              singletonList("com.jcraft")).validate().isValid()).isFalse();
        }

        @Test
        void blankRetainVersionIsIgnored() {
            rewriteRun(spec -> spec.recipe(new UpgradeDependencyVersion("*", "spring-cloud-config*", "3.1.4", null, true, singletonList(""))),
              pomXml(
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-config-dependencies</artifactId>
                          <version>3.1.2</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                  </project>
                  """,
                """
                  <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sample</groupId>
                    <artifactId>sample</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                      <dependencies>
                        <dependency>
                          <groupId>org.springframework.cloud</groupId>
                          <artifactId>spring-cloud-config-dependencies</artifactId>
                          <version>3.1.4</version>
                          <type>pom</type>
                          <scope>import</scope>
                        </dependency>
                      </dependencies>
                    </dependencyManagement>
                  </project>
                  """
              )
            );
        }
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4333")
    @Test
    void exactVersionWithPattern() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre", null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>25.0-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>29.0-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void mavenUsesLatestMentionedArtifactForResolution() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre", null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>25.0-jre</version>
                  </dependency>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>23.0</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>25.0-jre</version>
                  </dependency>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>29.0-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Disabled("Service Unavailable")
    @Test
    void exactVersionMissingInMavenMetadata() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.apache.hbase", "hbase-annotations", "1.4.14.1-mapr-640",
            null, null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <repositories>
                    <repository>
                        <id>hbase</id>
                        <url>https://repository.mapr.com/nexus/content/groups/mapr-public</url>
                        <snapshots>
                            <enabled>false</enabled>
                        </snapshots>
                    </repository>
                </repositories>
                <dependencies>
                  <dependency>
                    <groupId>org.apache.hbase</groupId>
                    <artifactId>hbase-annotations</artifactId>
                    <version>1.1.1-mapr-1602</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <repositories>
                    <repository>
                        <id>hbase</id>
                        <url>https://repository.mapr.com/nexus/content/groups/mapr-public</url>
                        <snapshots>
                            <enabled>false</enabled>
                        </snapshots>
                    </repository>
                </repositories>
                <dependencies>
                  <dependency>
                    <groupId>org.apache.hbase</groupId>
                    <artifactId>hbase-annotations</artifactId>
                    <version>1.4.14.1-mapr-640</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeVersionWithGroupIdAndArtifactIdDefinedAsMavenConfigProperty() {
        rewriteRun(
          spec -> spec
            .parser(MavenParser.builder()
              .property("quarkus.platform.group-id", "io.quarkus")
              .property("quarkus.platform.artifact-id", "quarkus-bom")
              .property("quarkus.platform.version", "1.11.7.Final"))
            .recipe(new UpgradeDependencyVersion("io.quarkus", "quarkus-universe-bom", "1.13.7.Final", null,
              null, null)),
          pomXml(
            """
              <project>
                  <groupId>org.openrewrite.example</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>${quarkus.platform.group-id}</groupId>
                              <artifactId>${quarkus.platform.artifact-id}</artifactId>
                              <version>${quarkus.platform.version}</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            spec -> spec.afterRecipe(p -> {
                  var results = p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
                  // `maven.config` properties are read-only at the moment, so version stays te same
                  assertThat(results.getPom().getProperties().get("quarkus.platform.version")).isEqualTo("1.11.7.Final");
              }
            )
          )
        );
    }

    @Test
    void doesNotDowngradeRegularDependencyVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.apache.tomcat.embed", "tomcat-embed-core", "10.1.33", null,
            null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>org.apache.tomcat.embed</groupId>
                          <artifactId>tomcat-embed-core</artifactId>
                          <version>10.1.43</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void doesNotDowngradeManagedDependencyVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.apache.tomcat.embed", "tomcat-embed-core", "10.1.33", null,
            null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.apache.tomcat.embed</groupId>
                              <artifactId>tomcat-embed-core</artifactId>
                              <version>10.1.43</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Test
    void upgradeBomInsteadOfOverridingDependency() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-core", "2.15.0", null,
            true, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson</groupId>
                              <artifactId>jackson-bom</artifactId>
                              <version>2.14.2</version>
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
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-databind</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson</groupId>
                              <artifactId>jackson-bom</artifactId>
                              <version>2.15.0</version>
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
                      <dependency>
                          <groupId>com.fasterxml.jackson.core</groupId>
                          <artifactId>jackson-databind</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }


    @Issue("https://github.com/moderneinc/customer-requests/issues/1968")
    @Test
    void upgradeBomWhenBomVersioningDiffersFromDependency() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.13.4.2", null,
            true, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson</groupId>
                              <artifactId>jackson-bom</artifactId>
                              <version>2.13.4</version>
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
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson</groupId>
                              <artifactId>jackson-bom</artifactId>
                              <version>2.13.4.20221013</version>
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
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5965")
    @Test
    void upgradeVersionForEjbTypeDependency() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.codeartisans.asadmin", "ejb-example", "0.12", null,
            null, null)),
          pomXml(
            """
              <project>
               <groupId>com.mycompany.app</groupId>
               <artifactId>my-app</artifactId>
               <version>1</version>
               <dependencies>
                <dependency>
              	  <groupId>org.codeartisans.asadmin</groupId>
              	  <artifactId>ejb-example</artifactId>
              	  <version>0.11</version>
              	  <type>ejb</type>
                </dependency>
               </dependencies>
              </project>
              """,
            """
              <project>
               <groupId>com.mycompany.app</groupId>
               <artifactId>my-app</artifactId>
               <version>1</version>
               <dependencies>
                <dependency>
              	  <groupId>org.codeartisans.asadmin</groupId>
              	  <artifactId>ejb-example</artifactId>
              	  <version>0.12</version>
              	  <type>ejb</type>
                </dependency>
               </dependencies>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5965")
    @Test
    void upgradeVersionForEjbTypeManagedDependency() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.codeartisans.asadmin", "ejb-example", "0.12", null,
            null, null)),
          pomXml(
            """
              <project>
               <groupId>com.mycompany.app</groupId>
               <artifactId>my-app</artifactId>
               <version>1</version>
               <dependencyManagement>
                <dependencies>
              	  <dependency>
              		  <groupId>org.codeartisans.asadmin</groupId>
              		  <artifactId>ejb-example</artifactId>
              		  <version>0.11</version>
              		  <type>ejb</type>
              	  </dependency>
                </dependencies>
               </dependencyManagement>
              </project>
              """,
            """
              <project>
               <groupId>com.mycompany.app</groupId>
               <artifactId>my-app</artifactId>
               <version>1</version>
               <dependencyManagement>
                <dependencies>
              	  <dependency>
              		  <groupId>org.codeartisans.asadmin</groupId>
              		  <artifactId>ejb-example</artifactId>
              		  <version>0.12</version>
              		  <type>ejb</type>
              	  </dependency>
                </dependencies>
               </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Test
    void shouldNotAddVersionToChildWhenParentDefinesInDependencyManagement() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.security", "spring-security-core", "4.2.16.RELEASE", null,
            true, null)),
          pomXml(
            """
              <project>
               <groupId>com.mycompany.app</groupId>
               <artifactId>parent</artifactId>
               <version>1</version>
               <packaging>pom</packaging>
               <dependencyManagement>
                <dependencies>
              	  <dependency>
              		  <groupId>org.springframework.security</groupId>
              		  <artifactId>spring-security-core</artifactId>
              		  <version>4.2.13.RELEASE</version>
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
               <dependencyManagement>
                <dependencies>
              	  <dependency>
              		  <groupId>org.springframework.security</groupId>
              		  <artifactId>spring-security-core</artifactId>
              		  <version>4.2.16.RELEASE</version>
              	  </dependency>
                </dependencies>
               </dependencyManagement>
              </project>
              """
          ),
          mavenProject("child",
            pomXml(
              """
                <project>
                	<parent>
                		<groupId>com.mycompany.app</groupId>
                		<artifactId>parent</artifactId>
                		<version>1</version>
                	</parent>
                	<groupId>com.mycompany.app</groupId>
                	<artifactId>child</artifactId>
                	<version>1</version>
                	<dependencies>
                		<dependency>
                			<groupId>org.springframework.security</groupId>
                			<artifactId>spring-security-core</artifactId>
                		</dependency>
                		<dependency>
                			<groupId>org.apache.logging.log4j</groupId>
                			<artifactId>log4j</artifactId>
                			<version>2.13.1</version>
                		</dependency>
                	</dependencies>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6321")
    @Test
    void upgradeMultipleManagedDependenciesWithWildcards() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                              <version>5.6.2</version>
                              <scope>test</scope>
                          </dependency>
                          <dependency>
                              <groupId>org.slf4j</groupId>
                              <artifactId>slf4j-api</artifactId>
                              <version>1.7.30</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                              <version>5.6.3</version>
                              <scope>test</scope>
                          </dependency>
                          <dependency>
                              <groupId>org.slf4j</groupId>
                              <artifactId>slf4j-api</artifactId>
                              <version>1.7.36</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          )
        );
    }

    @Test
    void shouldPreserveProjectParentVersionPropertyInDependencyVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "14.0", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>13.0</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>${project.version}</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            SourceSpec::skip
          ),
          mavenProject("my-child",
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>13.0</version>
                    </parent>
                    <artifactId>my-child</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>${project.parent.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void shouldPreserveProjectVersionPropertyInDependencyVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "14.0", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-app</artifactId>
                  <version>13.0</version>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>${project.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void shouldPreserveRevisionPropertyInDependencyVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "14.0", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany</groupId>
                  <artifactId>my-app</artifactId>
                  <version>${revision}</version>
                  <properties>
                      <revision>13.0</revision>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>${revision}</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void latestPatchFindsBackpatchWithoutVersionPattern() throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder()
          .addSubjectAlternativeName(InetAddress.getByName("localhost").getCanonicalHostName())
          .build();
        HandshakeCertificates serverCertificates = new HandshakeCertificates.Builder()
          .heldCertificate(certificate)
          .build();
        HandshakeCertificates clientCertificates = new HandshakeCertificates.Builder()
          .addTrustedCertificate(certificate.certificate())
          .build();

        try (var mockRepo = new MockWebServer()) {
            mockRepo.useHttps(serverCertificates.sslSocketFactory(), false);
            mockRepo.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path == null || !path.contains("/com/example/my-lib/")) {
                        return new MockResponse().setResponseCode(404);
                    }
                    if (path.endsWith("/maven-metadata.xml")) {
                        return new MockResponse().setResponseCode(200).setBody("""
                          <metadata>
                            <groupId>com.example</groupId>
                            <artifactId>my-lib</artifactId>
                            <versioning>
                              <versions>
                                <version>2.14.1</version>
                                <version>2.14.1.1-osera-00001</version>
                                <version>2.14.1.1-osera-00002</version>
                                <version>2.15.0</version>
                              </versions>
                            </versioning>
                          </metadata>
                          """);
                    }
                    if (path.endsWith(".pom")) {
                        String version = path.substring(path.lastIndexOf("/my-lib-") + "/my-lib-".length(), path.length() - ".pom".length());
                        return new MockResponse().setResponseCode(200).setBody("""
                          <project>
                            <modelVersion>4.0.0</modelVersion>
                            <groupId>com.example</groupId>
                            <artifactId>my-lib</artifactId>
                            <version>%s</version>
                          </project>
                          """.formatted(version));
                    }
                    return new MockResponse().setResponseCode(404);
                }
            });
            mockRepo.start();

            @SuppressWarnings("ConstantConditions")
            MavenSettings settings = MavenSettings.parse(Parser.Input.fromString(Path.of("settings.xml"),
              //language=xml
              """
                <settings>
                    <mirrors>
                        <mirror>
                            <mirrorOf>*</mirrorOf>
                            <name>mock</name>
                            <url>https://%s:%d</url>
                            <id>mock</id>
                        </mirror>
                    </mirrors>
                </settings>
                """.formatted(mockRepo.getHostName(), mockRepo.getPort())
            ), new InMemoryExecutionContext());

            OkHttpClient client = new OkHttpClient.Builder()
              .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager())
              .connectTimeout(Duration.ofSeconds(1))
              .readTimeout(Duration.ofSeconds(1))
              .build();

            rewriteRun(
              spec -> spec
                .recipe(new UpgradeDependencyVersion("com.example", "my-lib", "latest.patch", null, null, null))
                .executionContext(MavenExecutionContextView.view(
                    HttpSenderExecutionContextView.view(new InMemoryExecutionContext())
                      .setHttpSender(new OkHttpSender(client)))
                  .setMavenSettings(settings, "mock")),
              pomXml(
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
                      <version>1</version>
                      <dependencies>
                          <dependency>
                              <groupId>com.example</groupId>
                              <artifactId>my-lib</artifactId>
                              <version>2.14.1</version>
                          </dependency>
                      </dependencies>
                  </project>
                  """,
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
                      <version>1</version>
                      <dependencies>
                          <dependency>
                              <groupId>com.example</groupId>
                              <artifactId>my-lib</artifactId>
                              <version>2.14.1.1-osera-00002</version>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            );
        }
    }

    @Test
    void bomUpgradeSkipsSnapshotVersions() throws Exception {
        // Serve over TLS: MavenPomDownloader#normalizeRepository probes https first and only falls back to
        // http once that fails, so a plaintext mock costs two doomed handshakes per repository before anything
        // resolves.
        HeldCertificate certificate = new HeldCertificate.Builder()
          .addSubjectAlternativeName(InetAddress.getByName("localhost").getCanonicalHostName())
          .build();
        HandshakeCertificates serverCertificates = new HandshakeCertificates.Builder()
          .heldCertificate(certificate)
          .build();
        HandshakeCertificates clientCertificates = new HandshakeCertificates.Builder()
          .addTrustedCertificate(certificate.certificate())
          .build();

        try (var mockRepo = new MockWebServer()) {
            mockRepo.useHttps(serverCertificates.sslSocketFactory(), false);
            mockRepo.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path == null) {
                        return new MockResponse().setResponseCode(404);
                    }
                    // BOM metadata includes a SNAPSHOT version
                    if (path.contains("com/example/my-bom/maven-metadata.xml")) {
                        return new MockResponse().setResponseCode(200).setBody("""
                          <metadata>
                            <groupId>com.example</groupId>
                            <artifactId>my-bom</artifactId>
                            <versioning>
                              <versions>
                                <version>1.0.0</version>
                                <version>2.0.0-SNAPSHOT</version>
                                <version>2.0.0</version>
                              </versions>
                            </versioning>
                          </metadata>
                          """);
                    }
                    // BOM 1.0.0 manages my-lib at 1.0.0
                    if (path.contains("com/example/my-bom/1.0.0/my-bom-1.0.0.pom")) {
                        return new MockResponse().setResponseCode(200).setBody("""
                          <project>
                            <modelVersion>4.0.0</modelVersion>
                            <groupId>com.example</groupId>
                            <artifactId>my-bom</artifactId>
                            <version>1.0.0</version>
                            <packaging>pom</packaging>
                            <dependencyManagement>
                              <dependencies>
                                <dependency>
                                  <groupId>com.example</groupId>
                                  <artifactId>my-lib</artifactId>
                                  <version>1.0.0</version>
                                </dependency>
                              </dependencies>
                            </dependencyManagement>
                          </project>
                          """);
                    }
                    // BOM 2.0.0 manages my-lib at 2.0.0
                    if (path.contains("com/example/my-bom/2.0.0/my-bom-2.0.0.pom")) {
                        return new MockResponse().setResponseCode(200).setBody("""
                          <project>
                            <modelVersion>4.0.0</modelVersion>
                            <groupId>com.example</groupId>
                            <artifactId>my-bom</artifactId>
                            <version>2.0.0</version>
                            <packaging>pom</packaging>
                            <dependencyManagement>
                              <dependencies>
                                <dependency>
                                  <groupId>com.example</groupId>
                                  <artifactId>my-lib</artifactId>
                                  <version>2.0.0</version>
                                </dependency>
                              </dependencies>
                            </dependencyManagement>
                          </project>
                          """);
                    }
                    // SNAPSHOT BOM should never be requested — return 404
                    if (path.contains("2.0.0-SNAPSHOT")) {
                        return new MockResponse().setResponseCode(404);
                    }
                    // Dependency metadata
                    if (path.contains("com/example/my-lib/maven-metadata.xml")) {
                        return new MockResponse().setResponseCode(200).setBody("""
                          <metadata>
                            <groupId>com.example</groupId>
                            <artifactId>my-lib</artifactId>
                            <versioning>
                              <versions>
                                <version>1.0.0</version>
                                <version>2.0.0</version>
                              </versions>
                            </versioning>
                          </metadata>
                          """);
                    }
                    // Dependency POM
                    if (path.contains("com/example/my-lib/1.0.0/my-lib-1.0.0.pom")) {
                        return new MockResponse().setResponseCode(200).setBody("""
                          <project>
                            <modelVersion>4.0.0</modelVersion>
                            <groupId>com.example</groupId>
                            <artifactId>my-lib</artifactId>
                            <version>1.0.0</version>
                          </project>
                          """);
                    }
                    if (path.contains("com/example/my-lib/2.0.0/my-lib-2.0.0.pom")) {
                        return new MockResponse().setResponseCode(200).setBody("""
                          <project>
                            <modelVersion>4.0.0</modelVersion>
                            <groupId>com.example</groupId>
                            <artifactId>my-lib</artifactId>
                            <version>2.0.0</version>
                          </project>
                          """);
                    }
                    return new MockResponse().setResponseCode(404);
                }
            });
            mockRepo.start();

            @SuppressWarnings("ConstantConditions")
            MavenSettings settings = MavenSettings.parse(Parser.Input.fromString(Path.of("settings.xml"),
              //language=xml
              """
                <settings>
                    <mirrors>
                        <mirror>
                            <mirrorOf>*</mirrorOf>
                            <name>mock</name>
                            <url>https://%s:%d</url>
                            <id>mock</id>
                        </mirror>
                    </mirrors>
                </settings>
                """.formatted(mockRepo.getHostName(), mockRepo.getPort())
            ), new InMemoryExecutionContext());

            OkHttpClient client = new OkHttpClient.Builder()
              .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager())
              .connectTimeout(Duration.ofSeconds(1))
              .readTimeout(Duration.ofSeconds(1))
              .build();

            rewriteRun(
              spec -> spec
                .recipe(new UpgradeDependencyVersion("com.example", "my-lib", "2.x", null, true, null))
                .executionContext(MavenExecutionContextView.view(
                    HttpSenderExecutionContextView.view(new InMemoryExecutionContext())
                      .setHttpSender(new OkHttpSender(client)))
                  .setMavenSettings(settings, "mock")),
              pomXml(
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
                      <version>1</version>
                      <dependencyManagement>
                          <dependencies>
                              <dependency>
                                  <groupId>com.example</groupId>
                                  <artifactId>my-bom</artifactId>
                                  <version>1.0.0</version>
                                  <type>pom</type>
                                  <scope>import</scope>
                              </dependency>
                          </dependencies>
                      </dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.example</groupId>
                              <artifactId>my-lib</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """,
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
                      <version>1</version>
                      <dependencyManagement>
                          <dependencies>
                              <dependency>
                                  <groupId>com.example</groupId>
                                  <artifactId>my-bom</artifactId>
                                  <version>2.0.0</version>
                                  <type>pom</type>
                                  <scope>import</scope>
                              </dependency>
                          </dependencies>
                      </dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.example</groupId>
                              <artifactId>my-lib</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            );
            mockRepo.shutdown();
        }
    }

    @Test
    void doesNotThrowWhenManagedDependencyHasNullRequested() {
        // Older serialized LSTs can carry BOM-imported managed dependencies whose `requested` is null.
        // `MavenVisitor.isManagedDependencyTag` must not dereference it unconditionally, otherwise recipes
        // such as DependencyVulnerabilityCheck blow up with an NPE on otherwise valid poms.
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.flywaydb", "flyway-core", "10.15.0", "", true, null)),
          pomXml(
            """
              <project>
                  <groupId>com.example</groupId>
                  <artifactId>example</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.springframework.boot</groupId>
                              <artifactId>spring-boot-dependencies</artifactId>
                              <version>3.3.0</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            spec -> spec.beforeRecipe(doc -> doc.getMarkers().findFirst(MavenResolutionResult.class)
              .ifPresent(mrr -> mrr.getPom().getDependencyManagement().replaceAll(dm -> dm.withRequested(null))))
          )
        );
    }

    @Test
    void upgradesDependencyWhenResolvedRepositoryIsNull() {
        // Some LSTs are built without recording the origin repository on resolved dependencies (the
        // repository ends up null even for genuine external dependencies). Historically the recipe used a
        // null repository as the signal for "parsed from source" and silently skipped every such dependency.
        // The dependency is now recognized as external via the project artifacts collected during scanning,
        // so it is upgraded regardless of a missing origin repository. Here the version is defined by a
        // property in the same POM, mirroring the reported reproduction.
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.junit.jupiter", "junit-jupiter-api", "5.7.2", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <junit.version>5.6.2</junit.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>org.junit.jupiter</groupId>
                          <artifactId>junit-jupiter-api</artifactId>
                          <version>${junit.version}</version>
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
                      <junit.version>5.7.2</junit.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>org.junit.jupiter</groupId>
                          <artifactId>junit-jupiter-api</artifactId>
                          <version>${junit.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            spec -> spec.beforeRecipe(doc -> doc.getMarkers().findFirst(MavenResolutionResult.class)
              .ifPresent(mrr -> mrr.getDependencies().values()
                .forEach(deps -> deps.replaceAll(d -> d.withRepository(null)))))
          )
        );
    }

    @Nested
    class ImportedBomVersionProperty {
        @Language("xml")
        private static final String REMOTE_PARENT_POM = """
          <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.example</groupId>
              <artifactId>remote-parent</artifactId>
              <version>1.0.0</version>
              <packaging>pom</packaging>
              <properties>
                  <junit.version>5.10.0</junit.version>
              </properties>
              <dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>org.junit</groupId>
                          <artifactId>junit-bom</artifactId>
                          <version>${junit.version}</version>
                          <type>pom</type>
                          <scope>import</scope>
                      </dependency>
                  </dependencies>
              </dependencyManagement>
          </project>
          """;

        /**
         * Publish the parent pom to a temporary local repository, so that it resolves as a remote parent
         * rather than as a source file.
         */
        private ExecutionContext executionContextWithRemoteParent(Path localRepository) throws IOException {
            Path parentDir = localRepository.resolve("com/example/remote-parent/1.0.0");
            Files.createDirectories(parentDir);
            Files.writeString(parentDir.resolve("remote-parent-1.0.0.pom"), REMOTE_PARENT_POM);

            return MavenCentralMirrorExtension.withMavenCentralMirror(
              MavenExecutionContextView.view(new InMemoryExecutionContext(Throwable::printStackTrace))
                .setLocalRepository(MavenRepository.builder()
                  .id("local")
                  .uri(localRepository.toUri().toString())
                  .snapshots(false)
                  .knownToExist(true)
                  .build()));
        }

        @Test
        void bomVersionPropertyDeclaredLocallyButImportedByRemoteParent(@TempDir Path localRepository) throws IOException {
            ExecutionContext ctx = executionContextWithRemoteParent(localRepository);
            rewriteRun(
              spec -> spec
                .executionContext(ctx)
                .recipe(new UpgradeDependencyVersion("org.junit", "junit-bom", "5.10.2", null, null, null)),
              //language=xml
              pomXml(
                """
                  <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                          <groupId>com.example</groupId>
                          <artifactId>remote-parent</artifactId>
                          <version>1.0.0</version>
                          <relativePath/>
                      </parent>
                      <artifactId>app</artifactId>
                      <properties>
                          <junit.version>5.10.1</junit.version>
                      </properties>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """,
                """
                  <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                          <groupId>com.example</groupId>
                          <artifactId>remote-parent</artifactId>
                          <version>1.0.0</version>
                          <relativePath/>
                      </parent>
                      <artifactId>app</artifactId>
                      <properties>
                          <junit.version>5.10.2</junit.version>
                      </properties>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            );
        }

        @Test
        void noMetadataLookupForBomVersionPropertyOnlyDeclaredByRemoteParent(@TempDir Path localRepository) throws IOException {
            List<GroupArtifactVersion> metadataLookups = new ArrayList<>();
            ExecutionContext ctx = executionContextWithRemoteParent(localRepository);
            MavenExecutionContextView.view(ctx).setResolutionListener(new ResolutionEventListener() {
                @Override
                public void downloadMetadata(GroupArtifactVersion gav) {
                    metadataLookups.add(gav);
                }
            });
            rewriteRun(
              spec -> spec
                .executionContext(ctx)
                .recipe(new UpgradeDependencyVersion("org.junit", "junit-bom", "5.10.x", null, null, null))
                .afterRecipe(run -> assertThat(metadataLookups)
                  .noneMatch(gav -> "junit-bom".equals(gav.getArtifactId()))),
              //language=xml
              pomXml(
                """
                  <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                          <groupId>com.example</groupId>
                          <artifactId>remote-parent</artifactId>
                          <version>1.0.0</version>
                          <relativePath/>
                      </parent>
                      <artifactId>app</artifactId>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            );
        }

        @Test
        void childOverrideOfBomVersionPropertyDeclaredByLocalParent() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.junit", "junit-bom", "5.10.2", null, null, null)),
              mavenProject("parent",
                //language=xml
                pomXml(
                  """
                    <project>
                        <modelVersion>4.0.0</modelVersion>
                        <groupId>com.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0.0</version>
                        <packaging>pom</packaging>
                        <properties>
                            <junit.version>5.10.0</junit.version>
                        </properties>
                        <dependencyManagement>
                            <dependencies>
                                <dependency>
                                    <groupId>org.junit</groupId>
                                    <artifactId>junit-bom</artifactId>
                                    <version>${junit.version}</version>
                                    <type>pom</type>
                                    <scope>import</scope>
                                </dependency>
                            </dependencies>
                        </dependencyManagement>
                    </project>
                    """,
                  """
                    <project>
                        <modelVersion>4.0.0</modelVersion>
                        <groupId>com.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0.0</version>
                        <packaging>pom</packaging>
                        <properties>
                            <junit.version>5.10.2</junit.version>
                        </properties>
                        <dependencyManagement>
                            <dependencies>
                                <dependency>
                                    <groupId>org.junit</groupId>
                                    <artifactId>junit-bom</artifactId>
                                    <version>${junit.version}</version>
                                    <type>pom</type>
                                    <scope>import</scope>
                                </dependency>
                            </dependencies>
                        </dependencyManagement>
                    </project>
                    """
                ),
                mavenProject("app",
                  //language=xml
                  pomXml(
                    """
                      <project>
                          <modelVersion>4.0.0</modelVersion>
                          <parent>
                              <groupId>com.example</groupId>
                              <artifactId>parent</artifactId>
                              <version>1.0.0</version>
                          </parent>
                          <artifactId>app</artifactId>
                          <properties>
                              <junit.version>5.10.1</junit.version>
                          </properties>
                          <dependencies>
                              <dependency>
                                  <groupId>org.junit.jupiter</groupId>
                                  <artifactId>junit-jupiter-api</artifactId>
                              </dependency>
                          </dependencies>
                      </project>
                      """,
                    """
                      <project>
                          <modelVersion>4.0.0</modelVersion>
                          <parent>
                              <groupId>com.example</groupId>
                              <artifactId>parent</artifactId>
                              <version>1.0.0</version>
                          </parent>
                          <artifactId>app</artifactId>
                          <properties>
                              <junit.version>5.10.2</junit.version>
                          </properties>
                          <dependencies>
                              <dependency>
                                  <groupId>org.junit.jupiter</groupId>
                                  <artifactId>junit-jupiter-api</artifactId>
                              </dependency>
                          </dependencies>
                      </project>
                      """
                  )
                )
              )
            );
        }

        @Test
        void consecutiveUpgradesOfBomVersionPropertyDeclaredByLocalParent() {
            rewriteRun(
              spec -> spec.recipes(
                new UpgradeDependencyVersion("org.junit", "junit-bom", "5.10.1", null, null, null),
                new UpgradeDependencyVersion("org.junit", "junit-bom", "5.10.2", null, null, null)
              ),
              mavenProject("parent",
                //language=xml
                pomXml(
                  """
                    <project>
                        <modelVersion>4.0.0</modelVersion>
                        <groupId>com.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0.0</version>
                        <packaging>pom</packaging>
                        <properties>
                            <junit.version>5.10.0</junit.version>
                        </properties>
                        <dependencyManagement>
                            <dependencies>
                                <dependency>
                                    <groupId>org.junit</groupId>
                                    <artifactId>junit-bom</artifactId>
                                    <version>${junit.version}</version>
                                    <type>pom</type>
                                    <scope>import</scope>
                                </dependency>
                            </dependencies>
                        </dependencyManagement>
                    </project>
                    """,
                  """
                    <project>
                        <modelVersion>4.0.0</modelVersion>
                        <groupId>com.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0.0</version>
                        <packaging>pom</packaging>
                        <properties>
                            <junit.version>5.10.2</junit.version>
                        </properties>
                        <dependencyManagement>
                            <dependencies>
                                <dependency>
                                    <groupId>org.junit</groupId>
                                    <artifactId>junit-bom</artifactId>
                                    <version>${junit.version}</version>
                                    <type>pom</type>
                                    <scope>import</scope>
                                </dependency>
                            </dependencies>
                        </dependencyManagement>
                    </project>
                    """
                ),
                mavenProject("app",
                  //language=xml
                  pomXml(
                    """
                      <project>
                          <modelVersion>4.0.0</modelVersion>
                          <parent>
                              <groupId>com.example</groupId>
                              <artifactId>parent</artifactId>
                              <version>1.0.0</version>
                          </parent>
                          <artifactId>app</artifactId>
                          <dependencies>
                              <dependency>
                                  <groupId>org.junit.jupiter</groupId>
                                  <artifactId>junit-jupiter-api</artifactId>
                              </dependency>
                          </dependencies>
                      </project>
                      """
                  )
                )
              )
            );
        }

        @Test
        void doesNotChangePropertyWhenBomCoordinatesDoNotMatch(@TempDir Path localRepository) throws IOException {
            ExecutionContext ctx = executionContextWithRemoteParent(localRepository);
            rewriteRun(
              spec -> spec
                .executionContext(ctx)
                .recipe(new UpgradeDependencyVersion("org.junit.jupiter", "junit-jupiter-api", "5.10.2", null, null, null)),
              //language=xml
              pomXml(
                """
                  <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                          <groupId>com.example</groupId>
                          <artifactId>remote-parent</artifactId>
                          <version>1.0.0</version>
                          <relativePath/>
                      </parent>
                      <artifactId>app</artifactId>
                      <properties>
                          <junit.version>5.10.1</junit.version>
                      </properties>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            );
        }
        @Test
        void changesPropertyRatherThanPinningAVersionWhenOverridingManagedVersions(@TempDir Path localRepository) throws IOException {
            ExecutionContext ctx = executionContextWithRemoteParent(localRepository);
            rewriteRun(
              spec -> spec
                .executionContext(ctx)
                .recipe(new UpgradeDependencyVersion("org.junit*", "*", "5.10.2", null, true, null)),
              //language=xml
              pomXml(
                """
                  <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                          <groupId>com.example</groupId>
                          <artifactId>remote-parent</artifactId>
                          <version>1.0.0</version>
                          <relativePath/>
                      </parent>
                      <artifactId>app</artifactId>
                      <properties>
                          <junit.version>5.10.1</junit.version>
                      </properties>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """,
                """
                  <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                          <groupId>com.example</groupId>
                          <artifactId>remote-parent</artifactId>
                          <version>1.0.0</version>
                          <relativePath/>
                      </parent>
                      <artifactId>app</artifactId>
                      <properties>
                          <junit.version>5.10.2</junit.version>
                      </properties>
                      <dependencies>
                          <dependency>
                              <groupId>org.junit.jupiter</groupId>
                              <artifactId>junit-jupiter-api</artifactId>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            );
        }
    }

    /**
     * Two artifacts of a multi-module build share one version property declared by their parent and
     * resolve to different newer versions. Before the property was keyed on path and name alone, which
     * of the two reached the pom depended on `HashSet` iteration order. The repository serves no
     * `boot-a-3.2.0.pom`, so taking the higher of the two would leave a pom that no longer resolves.
     */
    @Test
    void sharedVersionPropertyResolvesToTheLowestUpgrade() throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder()
          .addSubjectAlternativeName(InetAddress.getByName("localhost").getCanonicalHostName())
          .build();
        HandshakeCertificates serverCertificates = new HandshakeCertificates.Builder()
          .heldCertificate(certificate)
          .build();
        HandshakeCertificates clientCertificates = new HandshakeCertificates.Builder()
          .addTrustedCertificate(certificate.certificate())
          .build();

        try (var mockRepo = new MockWebServer()) {
            mockRepo.useHttps(serverCertificates.sslSocketFactory(), false);
            mockRepo.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path == null) {
                        return new MockResponse().setResponseCode(404);
                    }
                    // boot-a stops at 3.1.0 while boot-b has published 3.2.0
                    Matcher metadata = Pattern.compile("com/example/boot/(boot-[ab])/maven-metadata\\.xml").matcher(path);
                    if (metadata.find()) {
                        return new MockResponse().setResponseCode(200).setBody("""
                          <metadata>
                            <groupId>com.example.boot</groupId>
                            <artifactId>%s</artifactId>
                            <versioning>
                              <versions>
                                <version>3.0.0</version>
                                <version>3.1.0</version>
                                %s
                              </versions>
                            </versioning>
                          </metadata>
                          """.formatted(metadata.group(1),
                          "boot-b".equals(metadata.group(1)) ? "<version>3.2.0</version>" : ""));
                    }
                    Matcher pom = Pattern.compile("com/example/boot/(boot-[ab])/([^/]+)/boot-[ab]-[^/]+\\.pom").matcher(path);
                    if (pom.find()) {
                        if ("boot-a".equals(pom.group(1)) && "3.2.0".equals(pom.group(2))) {
                            return new MockResponse().setResponseCode(404); // boot-a never published 3.2.0
                        }
                        return new MockResponse().setResponseCode(200).setBody("""
                          <project>
                            <modelVersion>4.0.0</modelVersion>
                            <groupId>com.example.boot</groupId>
                            <artifactId>%s</artifactId>
                            <version>%s</version>
                          </project>
                          """.formatted(pom.group(1), pom.group(2)));
                    }
                    return new MockResponse().setResponseCode(404);
                }
            });
            mockRepo.start();

            @SuppressWarnings("ConstantConditions")
            MavenSettings settings = MavenSettings.parse(Parser.Input.fromString(Path.of("settings.xml"),
              //language=xml
              """
                <settings>
                    <mirrors>
                        <mirror>
                            <mirrorOf>*</mirrorOf>
                            <name>mock</name>
                            <url>https://%s:%d</url>
                            <id>mock</id>
                        </mirror>
                    </mirrors>
                </settings>
                """.formatted(mockRepo.getHostName(), mockRepo.getPort())
            ), new InMemoryExecutionContext());

            OkHttpClient client = new OkHttpClient.Builder()
              .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager())
              .connectTimeout(Duration.ofSeconds(1))
              .readTimeout(Duration.ofSeconds(1))
              .build();

            rewriteRun(
              spec -> spec
                .recipe(new UpgradeDependencyVersion("com.example.boot", "*", "latest.release", null, null, null))
                .executionContext(MavenExecutionContextView.view(
                    HttpSenderExecutionContextView.view(new InMemoryExecutionContext())
                      .setHttpSender(new OkHttpSender(client)))
                  .setMavenSettings(settings, "mock")),
              mavenProject("parent",
                //language=xml
                pomXml(
                  """
                    <project>
                        <groupId>com.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0.0</version>
                        <packaging>pom</packaging>
                        <modules>
                            <module>child</module>
                        </modules>
                        <properties>
                            <boot.version>3.0.0</boot.version>
                        </properties>
                    </project>
                    """,
                  """
                    <project>
                        <groupId>com.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1.0.0</version>
                        <packaging>pom</packaging>
                        <modules>
                            <module>child</module>
                        </modules>
                        <properties>
                            <boot.version>3.1.0</boot.version>
                        </properties>
                    </project>
                    """
                ),
                mavenProject("child",
                  //language=xml
                  pomXml(
                    """
                      <project>
                          <parent>
                              <groupId>com.example</groupId>
                              <artifactId>parent</artifactId>
                              <version>1.0.0</version>
                          </parent>
                          <artifactId>child</artifactId>
                          <dependencies>
                              <dependency>
                                  <groupId>com.example.boot</groupId>
                                  <artifactId>boot-a</artifactId>
                                  <version>${boot.version}</version>
                              </dependency>
                              <dependency>
                                  <groupId>com.example.boot</groupId>
                                  <artifactId>boot-b</artifactId>
                                  <version>${boot.version}</version>
                              </dependency>
                          </dependencies>
                      </project>
                      """
                  )
                )
              )
            );
        }
    }

    @Test
    void upgradesDependencyWhoseScopeComesFromDependencyManagement() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre", null, null)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>com.google.guava</groupId>
                      <artifactId>guava</artifactId>
                      <version>25.0-jre</version>
                      <scope>test</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>25.0-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>com.google.guava</groupId>
                      <artifactId>guava</artifactId>
                      <version>29.0-jre</version>
                      <scope>test</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>29.0-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void propertyMovesToTheNewestVersionItsUsersShare() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.vavr", "vavr*", "0.10.x", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <vavr.version>0.10.0</vavr.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr</artifactId>
                          <version>${vavr.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr-jackson</artifactId>
                          <version>${vavr.version}</version>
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
                      <vavr.version>0.10.3</vavr.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr</artifactId>
                          <version>${vavr.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr-jackson</artifactId>
                          <version>${vavr.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void managedPropertyMovesToTheNewestVersionItsUsersShare() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.vavr", "vavr*", "0.10.x", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <vavr.version>0.10.0</vavr.version>
                  </properties>
                  <dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr</artifactId>
                          <version>${vavr.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr-jackson</artifactId>
                          <version>${vavr.version}</version>
                      </dependency>
                  </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr</artifactId>
                      </dependency>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr-jackson</artifactId>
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
                      <vavr.version>0.10.3</vavr.version>
                  </properties>
                  <dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr</artifactId>
                          <version>${vavr.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr-jackson</artifactId>
                          <version>${vavr.version}</version>
                      </dependency>
                  </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr</artifactId>
                      </dependency>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr-jackson</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void propertyStaysWhenOneOfItsUsersHasNothingNewer() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.vavr", "vavr*", "0.10.x", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <vavr.version>0.10.3</vavr.version>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr</artifactId>
                          <version>${vavr.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>io.vavr</groupId>
                          <artifactId>vavr-jackson</artifactId>
                          <version>${vavr.version}</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }
}
