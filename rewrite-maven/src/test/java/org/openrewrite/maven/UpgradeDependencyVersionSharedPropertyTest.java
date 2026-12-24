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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.Issue;
import org.openrewrite.Recipe;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.xml.ChangeTagValue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.maven.Assertions.pomXml;

/**
 * The contract for what {@link UpgradeDependencyVersion} may and may not do to a {@code <properties>}
 * entry that more than one dependency resolves its version through.
 * <p>
 * Every shape gets a matched pair, and the pairing is the point. The equivalent Gradle fix
 * (<a href="https://github.com/openrewrite/rewrite/pull/7491">#7491</a>) shipped with three tests, all
 * asserting that a shared variable is <em>not</em> bumped when that would break a sibling, and none
 * asserting that it still <em>is</em> bumped when it would not. The gate it introduced was therefore free
 * to be far stricter than intended — it detached every shared variable that had any untargeted
 * neighbour — and that went unnoticed until
 * <a href="https://github.com/openrewrite/rewrite/pull/7694">#7694</a> ten days later. Nesting the two
 * directions together makes shipping only half of a gate visible at a glance.
 * <p>
 * The coordinates are load-bearing. Since 2.20 {@code jackson-annotations} publishes bare minor versions
 * while every other Jackson 2.x artifact publishes three-part versions, so {@code 2.21} is a real release
 * of {@code jackson-annotations} and of nothing else. {@code 2.15.2} is published for all of them.
 */
@Issue("https://github.com/openrewrite/rewrite/issues/8656")
class UpgradeDependencyVersionSharedPropertyTest implements RewriteTest {

    /**
     * Published for {@code jackson-annotations}, and for no other Jackson 2.x artifact.
     */
    private static final String UNSHARED = "2.21";

    /**
     * Published for every Jackson 2.x artifact.
     */
    private static final String SHARED = "2.15.2";

    private static UpgradeDependencyVersion upgradeAnnotationsTo(String version) {
        return new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", version, null, true, null);
    }

    @Nested
    class PlainDependency {

        @Test
        void decouplesTargetWhenNeighbourLacksTheNewVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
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
        void bumpsPropertyWhenNeighbourPublishesTheNewVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(SHARED)),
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
    }

    @Nested
    class ManagedDependency {

        @Test
        void decouplesTargetWhenNeighbourLacksTheNewVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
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
                  </project>
                  """
              )
            );
        }

        @Test
        void bumpsPropertyWhenNeighbourPublishesTheNewVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(SHARED)),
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
                  </project>
                  """
              )
            );
        }
    }

    /**
     * The shape with the widest blast radius: over-decoupling here does not write one literal, it writes
     * an explicit version into every consuming module.
     */
    @Nested
    class PropertyInLocalParent {

        @Test
        void decouplesInTheConsumingModuleAndLeavesTheParentPropertyAlone() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
              pomXml(
                """
                  <project>
                      <groupId>com.mycompany</groupId>
                      <artifactId>my-parent</artifactId>
                      <version>1</version>
                      <packaging>pom</packaging>
                      <properties>
                          <jackson.version>2.10.5</jackson.version>
                      </properties>
                      <modules>
                          <module>annotations-module</module>
                          <module>core-module</module>
                      </modules>
                  </project>
                  """
              ),
              mavenProject("annotations-module",
                pomXml(
                  """
                    <project>
                        <parent>
                            <groupId>com.mycompany</groupId>
                            <artifactId>my-parent</artifactId>
                            <version>1</version>
                        </parent>
                        <artifactId>annotations-module</artifactId>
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
                            <groupId>com.mycompany</groupId>
                            <artifactId>my-parent</artifactId>
                            <version>1</version>
                        </parent>
                        <artifactId>annotations-module</artifactId>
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
              mavenProject("core-module",
                pomXml(
                  """
                    <project>
                        <parent>
                            <groupId>com.mycompany</groupId>
                            <artifactId>my-parent</artifactId>
                            <version>1</version>
                        </parent>
                        <artifactId>core-module</artifactId>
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

        @Test
        void bumpsTheParentPropertyAndLeavesEveryModuleOnIt() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(SHARED)),
              pomXml(
                """
                  <project>
                      <groupId>com.mycompany</groupId>
                      <artifactId>my-parent</artifactId>
                      <version>1</version>
                      <packaging>pom</packaging>
                      <properties>
                          <jackson.version>2.10.5</jackson.version>
                      </properties>
                      <modules>
                          <module>annotations-module</module>
                          <module>core-module</module>
                      </modules>
                  </project>
                  """,
                """
                  <project>
                      <groupId>com.mycompany</groupId>
                      <artifactId>my-parent</artifactId>
                      <version>1</version>
                      <packaging>pom</packaging>
                      <properties>
                          <jackson.version>2.15.2</jackson.version>
                      </properties>
                      <modules>
                          <module>annotations-module</module>
                          <module>core-module</module>
                      </modules>
                  </project>
                  """
              ),
              mavenProject("annotations-module",
                pomXml(
                  """
                    <project>
                        <parent>
                            <groupId>com.mycompany</groupId>
                            <artifactId>my-parent</artifactId>
                            <version>1</version>
                        </parent>
                        <artifactId>annotations-module</artifactId>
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
              mavenProject("core-module",
                pomXml(
                  """
                    <project>
                        <parent>
                            <groupId>com.mycompany</groupId>
                            <artifactId>my-parent</artifactId>
                            <version>1</version>
                        </parent>
                        <artifactId>core-module</artifactId>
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
    }

    @Nested
    class PluginDependency {

        @Test
        void decouplesTargetWhenNeighbourLacksTheNewVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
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
        void bumpsPropertyWhenNeighbourPublishesTheNewVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(SHARED)),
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
                          <jackson.version>2.15.2</jackson.version>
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
                  """
              )
            );
        }
    }

    @Nested
    class AnnotationProcessorPath {

        @Test
        void decouplesTargetWhenNeighbourLacksTheNewVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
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
                                  <groupId>org.apache.maven.plugins</groupId>
                                  <artifactId>maven-compiler-plugin</artifactId>
                                  <version>3.8.1</version>
                                  <configuration>
                                      <annotationProcessorPaths>
                                          <path>
                                              <groupId>com.fasterxml.jackson.core</groupId>
                                              <artifactId>jackson-annotations</artifactId>
                                              <version>${jackson.version}</version>
                                          </path>
                                      </annotationProcessorPaths>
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
                                  <groupId>org.apache.maven.plugins</groupId>
                                  <artifactId>maven-compiler-plugin</artifactId>
                                  <version>3.8.1</version>
                                  <configuration>
                                      <annotationProcessorPaths>
                                          <path>
                                              <groupId>com.fasterxml.jackson.core</groupId>
                                              <artifactId>jackson-annotations</artifactId>
                                              <version>2.21</version>
                                          </path>
                                      </annotationProcessorPaths>
                                  </configuration>
                              </plugin>
                          </plugins>
                      </build>
                  </project>
                  """
              )
            );
        }

        @Test
        void bumpsPropertyWhenNeighbourPublishesTheNewVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(SHARED)),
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
                                  <groupId>org.apache.maven.plugins</groupId>
                                  <artifactId>maven-compiler-plugin</artifactId>
                                  <version>3.8.1</version>
                                  <configuration>
                                      <annotationProcessorPaths>
                                          <path>
                                              <groupId>com.fasterxml.jackson.core</groupId>
                                              <artifactId>jackson-annotations</artifactId>
                                              <version>${jackson.version}</version>
                                          </path>
                                      </annotationProcessorPaths>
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
                      <properties>
                          <jackson.version>2.15.2</jackson.version>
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
                                  <groupId>org.apache.maven.plugins</groupId>
                                  <artifactId>maven-compiler-plugin</artifactId>
                                  <version>3.8.1</version>
                                  <configuration>
                                      <annotationProcessorPaths>
                                          <path>
                                              <groupId>com.fasterxml.jackson.core</groupId>
                                              <artifactId>jackson-annotations</artifactId>
                                              <version>${jackson.version}</version>
                                          </path>
                                      </annotationProcessorPaths>
                                  </configuration>
                              </plugin>
                          </plugins>
                      </build>
                  </project>
                  """
              )
            );
        }
    }

    /**
     * A glob reaches the same gate, and every consumer of the property is targeted. On {@code main} the
     * competing property writes race and the last one wins, breaking <em>both</em> dependencies — including
     * the one the recipe was asked to upgrade. Checking the new version against every consumer subsumes the
     * "targeted users must agree" phase that the Gradle recipe spells out separately.
     */
    @Nested
    class GlobTargetsEveryConsumer {

        @Test
        void decouplesEveryTargetWhenTheyResolveToDifferentVersions() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "*", "2.x", null, true, null)),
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
                // Asserted by shape rather than by literal, since `2.x` tracks whatever Jackson last published.
                spec -> spec.after(actual -> assertThat(actual)
                  .as("the shared property is left as it was")
                  .contains("<jackson.version>2.10.5</jackson.version>")
                  .as("every target is decoupled from it, so nothing is left pointing at a stale version")
                  .doesNotContain("${jackson.version}")
                  .as("and no dependency is left unresolvable")
                  .doesNotContain("Unable to download POM")
                  .actual())
              )
            );
        }

        @Test
        void bumpsPropertyWhenEveryTargetResolvesToTheSameVersion() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "*", SHARED, null, true, null)),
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
    }

    /**
     * The floor. A gate that fires here is over-correcting no matter how it is implemented, so these
     * must hold on {@code main} and after any fix.
     */
    @Nested
    class NotShared {

        @Test
        void bumpsPropertyWithASingleConsumerEvenToAnUnsharedVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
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
                      </dependencies>
                  </project>
                  """,
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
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
            );
        }

    }

    /**
     * Property identity is (declaring POM, name), not the name alone. Two modules that happen to use the
     * same property name for different artifact sets must not constrain one another.
     */
    @Nested
    class UnrelatedModules {

        @Test
        void sameNamedPropertyInAnUnrelatedModuleDoesNotBlockTheBump() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
              mavenProject("clean-module",
                pomXml(
                  """
                    <project>
                        <groupId>com.mycompany</groupId>
                        <artifactId>clean-module</artifactId>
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
                        <groupId>com.mycompany</groupId>
                        <artifactId>clean-module</artifactId>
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
              mavenProject("shared-module",
                pomXml(
                  """
                    <project>
                        <groupId>com.mycompany</groupId>
                        <artifactId>shared-module</artifactId>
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
                        <groupId>com.mycompany</groupId>
                        <artifactId>shared-module</artifactId>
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
              )
            );
        }
    }

    /**
     * A BOM coordinate and an artifact coordinate can share one property, and they are versioned on
     * different schemes — which is the same mismatch that produced the report, one level up.
     */
    @Nested
    class BomImport {

        @Test
        void decouplesTheImportWhenTheArtifactCannotFollowIt() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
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
                              <artifactId>jackson-annotations</artifactId>
                              <version>${jackson.version}</version>
                          </dependency>
                      </dependencies>
                  </project>
                  """,
                // Asserted by shape: which jackson-bom release carries annotations 2.21 is Jackson's business.
                spec -> spec.after(actual -> assertThat(actual)
                  .as("the shared property is left as it was")
                  .contains("<jackson.version>2.10.5</jackson.version>")
                  .as("and the import no longer resolves through it")
                  .doesNotContain("<version>${jackson.version}</version>")
                  .as("and nothing is left unresolvable")
                  .doesNotContain("Unable to download POM")
                  .actual())
              )
            );
        }
    }

    /**
     * The dependency carries no {@code <version>} of its own, so the write lands on the managed entry
     * instead. A different branch reaches the gate here than for a dependency that declares its own version.
     */
    @Nested
    class ManagedWithoutVersionTag {

        @Test
        void decouplesTheManagedEntryWhenNeighbourLacksTheNewVersion() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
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
    }

    /**
     * A version that merely contains a placeholder is not a version held in a property, and the recipe
     * declines to touch it rather than guessing which part of it is the version. The boundary is pinned
     * because the obvious repair — treating the text between the first {@code ${} and the last {@code }} as
     * a property name — reaches for a property that does not exist and would write through the gate.
     */
    @Nested
    class NotASingleProperty {

        @Test
        void leavesAVersionThatIsOnlyPartlyAPropertyAlone() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
              pomXml(
                """
                  <project>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>my-app</artifactId>
                      <version>1</version>
                      <properties>
                          <jackson.minor>10.5</jackson.minor>
                      </properties>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-annotations</artifactId>
                              <version>2.${jackson.minor}</version>
                          </dependency>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-core</artifactId>
                              <version>2.${jackson.minor}</version>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            );
        }
    }

    /**
     * A module of this build can consume the property too, and it is the one consumer no repository can
     * answer for — probing it 404s whether or not the bump is safe. Exempting it, which is the obvious way
     * to keep that 404 from blocking every property a module touches, reintroduces the reported bug with an
     * in-repo sibling in place of an external one.
     * <p>
     * There is deliberately no safe-direction twin here, and the absence is not the omission that #7491
     * shipped: a module's own version never coincides with an arbitrary new version of an external artifact,
     * so the gate has no branch that legitimately lets a module consumer through. What guards against this
     * rule leaking into builds it has no business touching is
     * {@link PropertyInLocalParent#bumpsTheParentPropertyAndLeavesEveryModuleOnIt()} — a multi-module build
     * whose property is still raised, because there the modules consume no property of their own.
     */
    @Nested
    class ProjectModuleNeighbour {

        @Test
        void decouplesTargetWhenAModuleOfThisBuildSharesTheProperty() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
              pomXml(
                """
                  <project>
                      <groupId>com.mycompany</groupId>
                      <artifactId>my-parent</artifactId>
                      <version>2.10.5</version>
                      <packaging>pom</packaging>
                      <modules>
                          <module>lib</module>
                          <module>app</module>
                      </modules>
                  </project>
                  """
              ),
              mavenProject("lib",
                pomXml(
                  """
                    <project>
                        <parent>
                            <groupId>com.mycompany</groupId>
                            <artifactId>my-parent</artifactId>
                            <version>2.10.5</version>
                        </parent>
                        <artifactId>lib</artifactId>
                    </project>
                    """
                )
              ),
              mavenProject("app",
                pomXml(
                  """
                    <project>
                        <parent>
                            <groupId>com.mycompany</groupId>
                            <artifactId>my-parent</artifactId>
                            <version>2.10.5</version>
                        </parent>
                        <artifactId>app</artifactId>
                        <properties>
                            <shared.version>2.10.5</shared.version>
                        </properties>
                        <dependencies>
                            <dependency>
                                <groupId>com.fasterxml.jackson.core</groupId>
                                <artifactId>jackson-annotations</artifactId>
                                <version>${shared.version}</version>
                            </dependency>
                            <dependency>
                                <groupId>com.mycompany</groupId>
                                <artifactId>lib</artifactId>
                                <version>${shared.version}</version>
                            </dependency>
                        </dependencies>
                    </project>
                    """,
                  """
                    <project>
                        <parent>
                            <groupId>com.mycompany</groupId>
                            <artifactId>my-parent</artifactId>
                            <version>2.10.5</version>
                        </parent>
                        <artifactId>app</artifactId>
                        <properties>
                            <shared.version>2.10.5</shared.version>
                        </properties>
                        <dependencies>
                            <dependency>
                                <groupId>com.fasterxml.jackson.core</groupId>
                                <artifactId>jackson-annotations</artifactId>
                                <version>2.21</version>
                            </dependency>
                            <dependency>
                                <groupId>com.mycompany</groupId>
                                <artifactId>lib</artifactId>
                                <version>${shared.version}</version>
                            </dependency>
                        </dependencies>
                    </project>
                    """
                )
              )
            );
        }
    }

    /**
     * {@code ${project.version}} and its siblings are intentional links to the project's own coordinates,
     * never versions to raise. {@code MavenVisitor#changeChildTagValue} refuses to touch them; a decouple
     * path that writes the version tag directly must refuse too, or it silently severs the link.
     */
    @Nested
    class ImplicitProperty {

        @Test
        void leavesAnImplicitProjectVersionLinkAlone() {
            rewriteRun(
              spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
              pomXml(
                """
                  <project>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>my-app</artifactId>
                      <version>2.10.5</version>
                      <dependencies>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-annotations</artifactId>
                              <version>${project.version}</version>
                          </dependency>
                          <dependency>
                              <groupId>com.fasterxml.jackson.core</groupId>
                              <artifactId>jackson-core</artifactId>
                              <version>${project.version}</version>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            );
        }
    }

    private static String dependency(String artifactId, String version) {
        return """
              <dependency>
                  <groupId>com.fasterxml.jackson.core</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
              </dependency>
          """.formatted(artifactId, version);
    }

    /**
     * The module's property also sets the version of {@code jackson-core}, which only its parent declares.
     */
    @Test
    void propertyOverridingTheOneAParentUses() {
        String parent = """
          <project>
              <groupId>com.mycompany.app</groupId>
              <artifactId>parent</artifactId>
              <version>1</version>
              <packaging>pom</packaging>
              <modules>
                  <module>app</module>
              </modules>
              <properties>
                  <jackson.version>2.10.4</jackson.version>
              </properties>
              <dependencies>
          %s    </dependencies>
          </project>
          """.formatted(dependency("jackson-core", "${jackson.version}"));
        String module = """
          <project>
              <parent>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
              </parent>
              <artifactId>app</artifactId>
              <properties>
                  <jackson.version>2.10.5</jackson.version>
              </properties>
              <dependencies>
          %s    </dependencies>
          </project>
          """;
        rewriteRun(
          spec -> spec.recipe(upgradeAnnotationsTo(UNSHARED)),
          pomXml(parent),
          mavenProject("app", pomXml(
            module.formatted(dependency("jackson-annotations", "${jackson.version}")),
            module.formatted(dependency("jackson-annotations", UNSHARED))
          ))
        );
    }

    /**
     * {@code opentelemetry-extension-incubator} ends at 1.36.0-alpha.
     */
    @Test
    void neighbourThatAddsTextToTheProperty() {
        String before = """
          <project>
              <groupId>com.mycompany.app</groupId>
              <artifactId>my-app</artifactId>
              <version>1</version>
              <properties>
                  <otel.version>1.32.0</otel.version>
              </properties>
              <dependencies>
                  <dependency>
                      <groupId>io.opentelemetry</groupId>
                      <artifactId>opentelemetry-api</artifactId>
                      <version>%s</version>
                  </dependency>
                  <dependency>
                      <groupId>io.opentelemetry</groupId>
                      <artifactId>opentelemetry-extension-incubator</artifactId>
                      <version>${otel.version}-alpha</version>
                  </dependency>
              </dependencies>
          </project>
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.opentelemetry", "opentelemetry-api", "1.40.0", null, true, null)),
          pomXml(before.formatted("${otel.version}"), before.formatted("1.40.0"))
        );
    }

    /**
     * {@code jjwt} isn't published at 0.11.5, but an earlier recipe has already replaced it.
     */
    @Test
    void neighbourAnEarlierRecipeReplaced() {
        String pom = """
          <project>
              <groupId>com.mycompany.app</groupId>
              <artifactId>my-app</artifactId>
              <version>1</version>
              <properties>
                  <jjwt.version>%s</jjwt.version>
              </properties>
              <dependencies>
                  <dependency>
                      <groupId>io.jsonwebtoken</groupId>
                      <artifactId>%s</artifactId>
                      <version>${jjwt.version}</version>
                  </dependency>
              </dependencies>
          </project>
          """;
        rewriteRun(
          spec -> spec.recipes(
            new ChangeDependencyGroupIdAndArtifactId("io.jsonwebtoken", "jjwt", "io.jsonwebtoken", "jjwt-api", "0.10.8", null),
            new UpgradeDependencyVersion("io.jsonwebtoken", "jjwt-api", "0.11.5", null, true, null)
          ),
          pomXml(pom.formatted("0.9.1", "jjwt"), pom.formatted("0.11.5", "jjwt-api"))
        );
    }

    /**
     * {@code okhttp-urlconnection} is published at 3.8.0, but {@code okhttp-ws}, which an earlier recipe replaced it
     * with, ends at 3.4.2.
     */
    @Test
    void neighbourAnEarlierRecipeIntroduced() {
        String pom = """
          <project>
              <groupId>com.mycompany.app</groupId>
              <artifactId>my-app</artifactId>
              <version>1</version>
              <properties>
                  <okhttp.version>3.2.0</okhttp.version>
              </properties>
              <dependencies>
                  <dependency>
                      <groupId>com.squareup.okhttp3</groupId>
                      <artifactId>okhttp</artifactId>
                      <version>%s</version>
                  </dependency>
                  <dependency>
                      <groupId>com.squareup.okhttp3</groupId>
                      <artifactId>%s</artifactId>
                      <version>${okhttp.version}</version>
                  </dependency>
              </dependencies>
          </project>
          """;
        rewriteRun(
          spec -> spec.recipes(
            new ChangeDependencyGroupIdAndArtifactId("com.squareup.okhttp3", "okhttp-urlconnection", "com.squareup.okhttp3", "okhttp-ws", null, null),
            new UpgradeDependencyVersion("com.squareup.okhttp3", "okhttp", "3.8.0", null, true, null)
          ),
          pomXml(pom.formatted("${okhttp.version}", "okhttp-urlconnection"), pom.formatted("3.8.0", "okhttp-ws"))
        );
    }

    @Test
    void neighbourAnEarlierRecipePinnedWithoutUpdatingTheModel() {
        String pom = """
          <project>
              <groupId>com.mycompany.app</groupId>
              <artifactId>my-app</artifactId>
              <version>1</version>
              <properties>
                  <okhttp.version>%s</okhttp.version>
              </properties>
              <dependencies>
                  <dependency>
                      <groupId>com.squareup.okhttp3</groupId>
                      <artifactId>okhttp</artifactId>
                      <version>${okhttp.version}</version>
                  </dependency>
                  <dependency>
                      <groupId>com.squareup.okhttp3</groupId>
                      <artifactId>okhttp-ws</artifactId>
                      <version>%s</version>
                  </dependency>
              </dependencies>
          </project>
          """;
        rewriteRun(
          spec -> spec.recipes(pinOkhttpWs(), upgradeOkhttp()),
          pomXml(pom.formatted("3.2.0", "${okhttp.version}"), pom.formatted("3.8.0", "3.4.2"))
        );
    }

    @Test
    void managedNeighbourAnEarlierRecipePinnedInTheParentOfItsUser() {
        String parent = """
          <project>
              <groupId>com.mycompany.app</groupId>
              <artifactId>parent</artifactId>
              <version>1</version>
              <packaging>pom</packaging>
              <modules>
                  <module>app</module>
              </modules>
              <properties>
                  <okhttp.version>%s</okhttp.version>
              </properties>
              <dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.squareup.okhttp3</groupId>
                          <artifactId>okhttp</artifactId>
                          <version>${okhttp.version}</version>
                      </dependency>
                      <dependency>
                          <groupId>com.squareup.okhttp3</groupId>
                          <artifactId>okhttp-ws</artifactId>
                          <version>%s</version>
                      </dependency>
                  </dependencies>
              </dependencyManagement>
          </project>
          """;
        rewriteRun(
          spec -> spec.recipes(pinOkhttpWs(), upgradeOkhttp()),
          pomXml(parent.formatted("3.2.0", "${okhttp.version}"), parent.formatted("3.8.0", "3.4.2")),
          mavenProject("app", pomXml(
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>app</artifactId>
                  <dependencies>
                      <dependency>
                          <groupId>com.squareup.okhttp3</groupId>
                          <artifactId>okhttp</artifactId>
                      </dependency>
                      <dependency>
                          <groupId>com.squareup.okhttp3</groupId>
                          <artifactId>okhttp-ws</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          ))
        );
    }

    @Nested
    class NeighbourAnEarlierRecipePinnedInAModule {
        private static final String PARENT = """
          <project>
              <groupId>com.mycompany.app</groupId>
              <artifactId>parent</artifactId>
              <version>1</version>
              <packaging>pom</packaging>
              <modules>
                  <module>app</module>
              </modules>
              <properties>
                  <okhttp.version>%s</okhttp.version>
              </properties>
          </project>
          """;
        private static final String MODULE = """
          <project>
              <parent>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
              </parent>
              <artifactId>app</artifactId>
              <dependencies>
                  <dependency>
                      <groupId>com.squareup.okhttp3</groupId>
                      <artifactId>okhttp</artifactId>
                      <version>%s</version>
                  </dependency>
                  <dependency>
                      <groupId>com.squareup.okhttp3</groupId>
                      <artifactId>okhttp-ws</artifactId>
                      <version>%s</version>
                  </dependency>
              </dependencies>
          </project>
          """;

        private static final String PIN_AND_UPGRADE = """
          type: specs.openrewrite.org/v1beta/recipe
          name: com.mycompany.PinAndUpgrade
          displayName: Pin `okhttp-ws` and upgrade `okhttp`
          description: Pins one dependency and upgrades the other.
          causesAnotherCycle: true
          recipeList:
            - org.openrewrite.xml.ChangeTagValue:
                elementName: //dependency[artifactId='okhttp-ws']/version
                newValue: 3.4.2
            - org.openrewrite.maven.UpgradeDependencyVersion:
                groupId: com.squareup.okhttp3
                artifactId: okhttp
                newVersion: 3.8.0
                overrideManagedVersion: true
          """;

        @Test
        void bumpsTheParentPropertyWhenAnotherCycleFollows() {
            rewriteRun(
              // The parent is edited before the module that pins okhttp-ws, so its property follows a cycle later
              spec -> spec.recipeFromYaml(PIN_AND_UPGRADE, "com.mycompany.PinAndUpgrade")
                .expectedCyclesThatMakeChanges(2),
              pomXml(PARENT.formatted("3.2.0"), PARENT.formatted("3.8.0")),
              mavenProject("app", pomXml(
                MODULE.formatted("${okhttp.version}", "${okhttp.version}"),
                MODULE.formatted("${okhttp.version}", "3.4.2")
              ))
            );
        }

        @Test
        void decouplesPluginDependencyEvenWhenAnotherCycleFollows() {
            String module = """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>app</artifactId>
                  <dependencies>
                      <dependency>
                          <groupId>com.squareup.okhttp3</groupId>
                          <artifactId>okhttp-ws</artifactId>
                          <version>%s</version>
                      </dependency>
                  </dependencies>
                  <build>
                      <plugins>
                          <plugin>
                              <groupId>org.apache.maven.plugins</groupId>
                              <artifactId>maven-antrun-plugin</artifactId>
                              <version>3.1.0</version>
                              <dependencies>
                                  <dependency>
                                      <groupId>com.squareup.okhttp3</groupId>
                                      <artifactId>okhttp</artifactId>
                                      <version>%s</version>
                                  </dependency>
                              </dependencies>
                          </plugin>
                      </plugins>
                  </build>
              </project>
              """;
            rewriteRun(
              spec -> spec.recipeFromYaml(PIN_AND_UPGRADE, "com.mycompany.PinAndUpgrade"),
              pomXml(PARENT.formatted("3.2.0")),
              mavenProject("app", pomXml(
                module.formatted("${okhttp.version}", "${okhttp.version}"),
                module.formatted("3.4.2", "3.8.0")
              ))
            );
        }

        @Test
        void decouplesTargetWhenNoOtherCycleFollows() {
            rewriteRun(
              spec -> spec.recipes(pinOkhttpWs(), upgradeOkhttp()),
              pomXml(PARENT.formatted("3.2.0")),
              mavenProject("app", pomXml(
                MODULE.formatted("${okhttp.version}", "${okhttp.version}"),
                MODULE.formatted("3.8.0", "3.4.2")
              ))
            );
        }
    }

    @Test
    void inactiveProfileManagesDependencyWithoutGroupId() {
        String parent = """
          <project>
              <groupId>com.mycompany.app</groupId>
              <artifactId>parent</artifactId>
              <version>1</version>
              <packaging>pom</packaging>
              <modules>
                  <module>app</module>
              </modules>
              <properties>
                  <okhttp.version>%s</okhttp.version>
              </properties>
              <dependencies>
                  <dependency>
                      <groupId>com.squareup.okhttp3</groupId>
                      <artifactId>okhttp</artifactId>
                      <version>${okhttp.version}</version>
                  </dependency>
              </dependencies>
          </project>
          """;
        rewriteRun(
          spec -> spec.recipe(upgradeOkhttp()),
          pomXml(parent.formatted("3.2.0"), parent.formatted("3.8.0")),
          mavenProject("app", pomXml(
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>app</artifactId>
                  <profiles>
                      <profile>
                          <id>inactive</id>
                          <dependencyManagement>
                              <dependencies>
                                  <dependency>
                                      <artifactId>okhttp-ws</artifactId>
                                      <version>3.4.2</version>
                                  </dependency>
                              </dependencies>
                          </dependencyManagement>
                      </profile>
                  </profiles>
              </project>
              """
          ))
        );
    }

    private static Recipe pinOkhttpWs() {
        // The last release of okhttp-ws. An XML recipe leaves the resolved Maven model as it was
        return new ChangeTagValue("//dependency[artifactId='okhttp-ws']/version", null, "3.4.2", null);
    }

    private static UpgradeDependencyVersion upgradeOkhttp() {
        return new UpgradeDependencyVersion("com.squareup.okhttp3", "okhttp", "3.8.0", null, true, null);
    }
}
