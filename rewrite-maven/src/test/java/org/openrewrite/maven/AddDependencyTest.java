/*
 * Copyright 2020 the original author or authors.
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

import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.java.ChangePackage;
import org.openrewrite.java.JavaParser;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.openrewrite.java.Assertions.*;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.test.RewriteTest.toRecipe;

@SuppressWarnings("NewClassNamingConvention")
class AddDependencyTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(JavaParser.fromJavaVersion()
          .classpath(
            "junit-jupiter-api",
            "guava",
            "jackson-databind",
            "jackson-core"));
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

    @DocumentExample
    @Test
    void addDependenciesOnEmptyProject() {
        rewriteRun(
          spec -> spec.recipe(new AddDependency("com.google.guava", "guava", "29.0-jre", null, null, true, null, null, null, null, null, null)),
          pomXml("""
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
              </project>""",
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
              </project>"""
          )
        );
    }

    @Test
    @Disabled("2026-05-04 temporarily disabled after Artifactory introduction")
    void dontAddDuplicateIfUpdateModelOnPriorRecipeCycleFailed() {
        rewriteRun(
          spec -> spec
            .recipe(addDependency("doesnotexist:doesnotexist:1", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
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
                        <!--~~(Unable to download POM: doesnotexist:doesnotexist:1. Tried repositories:
                https://repo.maven.apache.org/maven2: HTTP 404)~~>--><dependency>
                            <groupId>doesnotexist</groupId>
                            <artifactId>doesnotexist</artifactId>
                            <version>1</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void pomType() {
        rewriteRun(
          spec -> spec
            .recipe(new AddDependency("com.google.guava", "guava", "29.0-jre", null, null, null, null, "pom", null, null, null, null)),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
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
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>29.0-jre</version>
                            <type>pom</type>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.math.*", "com.google.common.math.IntMath"})
    void onlyIfUsingTestScope(String onlyIfUsing) {
        rewriteRun(
          spec -> spec.recipe(
            addDependency("com.google.guava:guava:29.0-jre", onlyIfUsing)),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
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
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>29.0-jre</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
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
          mavenProject("uses",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>uses</artifactId>
                    <version>1</version>
                </project>
                """,
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>uses</artifactId>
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
          ),
          mavenProject("nouses",
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>nouses</artifactId>
                    <version>1</version>
                </project>
                """)
          )
        );
    }

    @Test
    void addDependencyWithClassifier() {
        var addDep = new AddDependency("io.netty", "netty-tcnative-boringssl-static", "2.0.54.Final", null,
          "compile", true, "com.google.common.math.IntMath", null, "linux-x86_64", false, null, null);
        rewriteRun(
          spec -> spec.recipe(addDep),
          mavenProject(
            "project",
            srcMainJava(
              java(usingGuavaIntMath)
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
                            <groupId>io.netty</groupId>
                            <artifactId>netty-tcnative-boringssl-static</artifactId>
                            <version>2.0.54.Final</version>
                            <classifier>linux-x86_64</classifier>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void notUsingType() {
        rewriteRun(
          spec -> spec.recipe(addDependency(
            "com.google.guava:guava:29.0-jre",
            "com.google.common.collect.ImmutableMap"
          )),
          mavenProject(
            "project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                </project>
                """
            )
          )
        );
    }

    @Test
    void addInOrder() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject(
            "project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>commons-lang</groupId>
                            <artifactId>commons-lang</artifactId>
                            <version>1.0</version>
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
                        <dependency>
                            <groupId>commons-lang</groupId>
                            <artifactId>commons-lang</artifactId>
                            <version>1.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void doNotAddBecauseAlreadyTransitive() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.junit.jupiter:junit-jupiter-api:5.x", "org.junit.jupiter.api.*", true)),
          mavenProject(
            "project",
            srcTestJava(
              java(
                """
                  class MyTest {
                      @org.junit.jupiter.api.Test
                      void test() {}
                  }
                  """
              )
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.junit.jupiter</groupId>
                            <artifactId>junit-jupiter-engine</artifactId>
                            <version>5.7.1</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void doNotAddBecauseAlreadyTransitiveNoCompileScope() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.junit.jupiter:junit-jupiter-api:5.10.3", null, true)),
          mavenProject(
            "project",
            srcTestJava(
              java(
                """
                  class MyTest {
                      @org.junit.jupiter.api.Test
                      void test() {}
                  }
                  """
              )
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.junit.jupiter</groupId>
                            <artifactId>junit-jupiter-engine</artifactId>
                            <version>5.7.1</version>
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
    void addDependencyAcceptsTransitiveAlreadyInTestScope() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.junit.jupiter:junit-jupiter-api:5.10.3", "org.junit.jupiter..*", true)),
          mavenProject(
            "project",
            srcMainJava(
              java(
                """
                  class MyMain {
                      @org.junit.jupiter.api.Test
                      void test() {}
                  }
                  """
              )
            ),
            srcTestJava(
              java(
                """
                  class MyTest {
                      @org.junit.jupiter.api.Test
                      void test() {}
                  }
                  """
              )
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.junit.jupiter</groupId>
                            <artifactId>junit-jupiter-engine</artifactId>
                            <version>5.7.1</version>
                            <scope>test</scope>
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
                            <groupId>org.junit.jupiter</groupId>
                            <artifactId>junit-jupiter-api</artifactId>
                            <version>5.10.3</version>
                        </dependency>
                        <dependency>
                            <groupId>org.junit.jupiter</groupId>
                            <artifactId>junit-jupiter-engine</artifactId>
                            <version>5.7.1</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.math.*", "com.google.common.math.IntMath"})
    void semverSelector(String onlyIfUsing) {
        rewriteRun(
          spec -> spec.recipe(new AddDependency("com.google.guava", "guava", "29.x", "-jre", null, false, onlyIfUsing,
            null, null, false, null, null)),
          mavenProject(
            "project",
            srcMainJava(
              java(usingGuavaIntMath)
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
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>29.0-jre</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void addTestDependenciesAfterCompile() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject(
            "project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>commons-lang</groupId>
                            <artifactId>commons-lang</artifactId>
                            <version>1.0</version>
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
                            <groupId>commons-lang</groupId>
                            <artifactId>commons-lang</artifactId>
                            <version>1.0</version>
                        </dependency>
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>29.0-jre</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1392")
    @Test
    void preserveNonTagContent() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject(
            "project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <!-- comment 1 -->
                    <?processing instruction1?>
                    <dependencies>
                        <!-- comment 2 -->
                        <?processing instruction2?>
                        <dependency>
                            <groupId>commons-lang</groupId>
                            <artifactId>commons-lang</artifactId>
                            <version>1.0</version>
                        </dependency>
                        <!-- comment 3 -->
                        <?processing instruction3?>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <!-- comment 1 -->
                    <?processing instruction1?>
                    <dependencies>
                        <!-- comment 2 -->
                        <?processing instruction2?>
                        <dependency>
                            <groupId>commons-lang</groupId>
                            <artifactId>commons-lang</artifactId>
                            <version>1.0</version>
                        </dependency>
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>29.0-jre</version>
                            <scope>test</scope>
                        </dependency>
                        <!-- comment 3 -->
                        <?processing instruction3?>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void addDependencyDoesntAddWhenExistingDependency() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:28.0-jre", "com.google.common.math.IntMath")),
          mavenProject(
            "project",
            srcMainJava(
              java(usingGuavaIntMath)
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
                            <version>28.0-jre</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3458")
    @Test
    void addDependencyOopsAllComments() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject(
            "project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                        <!-- my cool dependencies section -->
                        <!-- etc -->
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                        <!-- my cool dependencies section -->
                        <!-- etc -->
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>29.0-jre</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void useManagedIfSameVersion() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:28.0-jre", "com.google.common.math.IntMath")),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>28.0-jre</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          ),
          mavenProject(
            "server",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                </project>
                """,
              """
                <project>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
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

    @Test
    void useAndUpdateManagedIfLocallyManaged() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:28.0-jre", "com.google.common.math.IntMath")),
          mavenProject(
            "server",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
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
                                <version>27.0-jre</version>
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
                                <groupId>com.google.guava</groupId>
                                <artifactId>guava</artifactId>
                                <version>28.0-jre</version>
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
          )
        );
    }

    @Test
    void useAndUpdateManagedIfLocallyManagedWithProperty() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:28.0-jre", "com.google.common.math.IntMath")),
          mavenProject(
            "other",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <properties>
                        <guava.version>27.0-jre</guava.version>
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
    void useRequestedVersionIfGreaterThanManaged() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:28.0-jre", "com.google.common.math.IntMath")),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>27.0-jre</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          ),
          mavenProject(
            "server",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                </project>
                """,
              """
                <project>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>28.0-jre</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void upgradeExistingDependencyThatIsTheOnlyMemberOfItsFamily() {
        rewriteRun(
          spec -> spec.recipe(new AddDependency("org.apache.commons", "commons-lang3", "3.12.0",
            null, null, false, null, null, null, null, "org.apache.commons*", null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>org.apache.commons</groupId>
                          <artifactId>commons-lang3</artifactId>
                          <version>3.10</version>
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
                          <groupId>org.apache.commons</groupId>
                          <artifactId>commons-lang3</artifactId>
                          <version>3.12.0</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void useRequestedVersionInUseByOtherMembersOfTheFamily() {
        rewriteRun(
          spec -> spec.recipe(new AddDependency("com.fasterxml.jackson.module", "jackson-module-afterburner", "2.10.5",
            null, null, false, "com.fasterxml.jackson.databind.*", null, null, null, "com.fasterxml.*", null)),
          mavenProject(
            "project",
            srcMainJava(
              java(
                """
                  public class A {
                      com.fasterxml.jackson.databind.ObjectMapper mapper;
                  }
                  """
              )
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <properties>
                        <jackson.version>2.12.0</jackson.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-databind</artifactId>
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
                        <jackson.version>2.12.0</jackson.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-databind</artifactId>
                            <version>${jackson.version}</version>
                        </dependency>
                        <dependency>
                            <groupId>com.fasterxml.jackson.module</groupId>
                            <artifactId>jackson-module-afterburner</artifactId>
                            <version>${jackson.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1443")
    @Test
    void addTransitiveDependencyAsDirect() {
        rewriteRun(
          spec -> spec.recipe(addDependency(
            "com.fasterxml.jackson.core:jackson-core:2.12.0",
            "com.fasterxml.jackson.core.*"
          )),
          mavenProject(
            "project",
            srcMainJava(
              java(
                """
                  public class A {
                      com.fasterxml.jackson.core.Versioned v;
                  }
                  """
              )
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-databind</artifactId>
                            <version>2.12.0</version>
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
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-core</artifactId>
                            <version>2.12.0</version>
                        </dependency>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-databind</artifactId>
                            <version>2.12.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2255")
    @ParameterizedTest
    @ValueSource(strings = {"provided", "runtime"})
    void addScopedDependency(String scope) {
        rewriteRun(
          spec -> spec.recipe(addDependency(
            "com.fasterxml.jackson.core:jackson-core:2.12.0",
            "com.fasterxml.jackson.core.*",
            scope
          )),
          mavenProject(
            "project",
            srcMainJava(
              java(
                """
                  public class A {
                      com.fasterxml.jackson.core.Versioned v;
                  }
                  """
              )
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
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-core</artifactId>
                            <version>2.12.0</version>
                            <scope>%s</scope>
                        </dependency>
                    </dependencies>
                </project>
                """.formatted(scope)
            )
          )
        );
    }

    @Test
    void scopedDependencyNotAddedWhenTypeOnlyInMainSources() {
        rewriteRun(
          spec -> spec.recipe(addDependency(
            "com.fasterxml.jackson.core:jackson-core:2.12.0",
            "com.fasterxml.jackson.core.*",
            "test"
          )),
          mavenProject(
            "project",
            srcMainJava(
              java(
                """
                  public class A {
                      com.fasterxml.jackson.core.Versioned v;
                  }
                  """
              )
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                </project>
                """
            )
          )
        );
    }

    @Test
    void scopedDependencyAddedWhenTypeInTestSources() {
        rewriteRun(
          spec -> spec.recipe(addDependency(
            "com.fasterxml.jackson.core:jackson-core:2.12.0",
            "com.fasterxml.jackson.core.*",
            "test"
          )),
          mavenProject(
            "project",
            srcTestJava(
              java(
                """
                  public class A {
                      com.fasterxml.jackson.core.Versioned v;
                  }
                  """
              )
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
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-core</artifactId>
                            <version>2.12.0</version>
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
    void addDependencyToProjectsThatNeedIt() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath", "compile")),
          mavenProject("root",
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>root</artifactId>
                    <version>1</version>
                    <packaging>pom</packaging>
                    <modules>
                        <module>project1</module>
                        <module>project2</module>
                    </modules>
                </project>
                """
            )
          ),
          mavenProject("project1",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>project1</artifactId>
                    <version>1</version>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>root</artifactId>
                        <version>1</version>
                    </parent>
                </project>
                """,
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>project1</artifactId>
                    <version>1</version>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>root</artifactId>
                        <version>1</version>
                    </parent>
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
          ),
          mavenProject("project2",
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>project2</artifactId>
                    <version>1</version>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>root</artifactId>
                        <version>1</version>
                    </parent>
                </project>
                """
            )
          )
        );
    }

    @Test
    void preferRootPom() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre")),
          mavenProject("root",
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>root</artifactId>
                    <version>1</version>
                    <packaging>pom</packaging>
                    <modules>
                        <module>project1</module>
                        <module>project2</module>
                    </modules>
                </project>
                """,
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>root</artifactId>
                    <version>1</version>
                    <packaging>pom</packaging>
                    <modules>
                        <module>project1</module>
                        <module>project2</module>
                    </modules>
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
          ),
          mavenProject("project1",
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>project1</artifactId>
                    <version>1</version>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>root</artifactId>
                        <version>1</version>
                    </parent>
                </project>
                """)
          ),
          mavenProject("project2",
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>project2</artifactId>
                    <version>1</version>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>root</artifactId>
                        <version>1</version>
                    </parent>
                </project>
                """
            )
          )
        );
    }

    @Test
    void rawVisitorDoesNotDuplicate() {
        rewriteRun(
          spec -> spec.recipe(
            toRecipe()
              .withDisplayName("Add dependency")
              .withName("Uses AddDependencyVisitor directly to validate that it will not add a dependency multiple times")
              .withGetVisitor(() -> new AddDependencyVisitor(
                "com.google.guava",
                "guava",
                "29.0-jre",
                null,
                "test",
                null,
                null,
                null,
                null,
                null
              ))
          ),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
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
                            <version>29.0-jre</version>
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
    void noCompileScopeDependency() {
        rewriteRun(
          spec -> spec.recipe(addDependency("jakarta.xml.bind:jakarta.xml.bind-api:latest.release", "com.google.common.math.IntMath", true)),
          mavenProject(
            "project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>org.springframework.samples</groupId>
                  <artifactId>spring-petclinic</artifactId>
                  <version>2.7.3</version>

                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.0.5</version>
                  </parent>
                  <name>petclinic</name>

                  <properties>
                    <jakarta-servlet.version>5.0.0</jakarta-servlet.version>

                    <java.version>17</java.version>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                    <project.reporting.outputEncoding>UTF-8</project.reporting.outputEncoding>

                    <webjars-bootstrap.version>5.1.3</webjars-bootstrap.version>
                    <webjars-font-awesome.version>4.7.0</webjars-font-awesome.version>

                    <jacoco.version>0.8.8</jacoco.version>

                  </properties>

                  <dependencies>
                    <dependency>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-data-jpa</artifactId>
                    </dependency>
                  </dependencies>

                </project>
                """,
              """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>org.springframework.samples</groupId>
                  <artifactId>spring-petclinic</artifactId>
                  <version>2.7.3</version>

                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.0.5</version>
                  </parent>
                  <name>petclinic</name>

                  <properties>
                    <jakarta-servlet.version>5.0.0</jakarta-servlet.version>

                    <java.version>17</java.version>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                    <project.reporting.outputEncoding>UTF-8</project.reporting.outputEncoding>

                    <webjars-bootstrap.version>5.1.3</webjars-bootstrap.version>
                    <webjars-font-awesome.version>4.7.0</webjars-font-awesome.version>

                    <jacoco.version>0.8.8</jacoco.version>

                  </properties>

                  <dependencies>
                    <dependency>
                      <groupId>jakarta.xml.bind</groupId>
                      <artifactId>jakarta.xml.bind-api</artifactId>
                    </dependency>
                    <dependency>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-data-jpa</artifactId>
                    </dependency>
                  </dependencies>

                </project>
                """
            )
          )
        );
    }

    @Test
    void addDependenciesOnEmptyProjectWithMavenProject() {
        rewriteRun(
          spec -> spec.recipe(new AddDependency("com.google.guava", "guava", "29.0-jre", null, null, true, null, null, null, null, null, null)),
          mavenProject("my-app", pomXml("""
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                </project>""",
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
                </project>"""
            )
          ));
    }

    @Test
    void dependencyThatIsTransitivelyProvidedWithWrongScopeShouldBeAdded() {
        rewriteRun(
          spec -> spec
            .parser(JavaParser.fromJavaVersion()
              .dependsOn(
                """
                  package main.java.checkerframework.checker.nullness.qual;
                  public @interface NonNull {}
                  """
              )
            )
            .recipes(
              new AddDependency("org.checkerframework", "checker-qual", "3.44.0",
                null, null, null, "main.java.checkerframework..*", null, null, null, null,
                true),
              new ChangePackage("main.java.checkerframework", "org.checkerframework", true)
            ),
          mavenProject("parent",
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
                    <dependencies>
                        <!-- Has transitive dependency on org.checkerframework:checker-qual -->
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>31.1-jre</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            ),
            mavenProject("child",
              srcMainJava(
                java(
                  """
                    import main.java.checkerframework.checker.nullness.qual.NonNull;
                    class Foo {}
                    """,
                  """
                    import org.checkerframework.checker.nullness.qual.NonNull;
                    class Foo {}
                    """
                )
              ),
              pomXml(
                """
                  <project>
                      <parent>
                          <groupId>com.mycompany.app</groupId>
                          <artifactId>parent</artifactId>
                          <version>1</version>
                          <relativePath>../pom.xml</relativePath>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>31.1-jre</version>
                              <scope>test</scope>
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
                          <relativePath>../pom.xml</relativePath>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                          <dependency>
                              <groupId>org.checkerframework</groupId>
                              <artifactId>checker-qual</artifactId>
                              <version>3.44.0</version>
                          </dependency>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>31.1-jre</version>
                              <scope>test</scope>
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
    void dependencyThatIsTransitivelyProvidedWithCorrectScopeShouldNotBeAdded() {
        rewriteRun(
          spec -> spec
            .parser(JavaParser.fromJavaVersion()
              .dependsOn(
                """
                  package main.java.checkerframework.checker.nullness.qual;
                  public @interface NonNull {}
                  """
              )
            )
            .recipes(
              new AddDependency("org.checkerframework", "checker-qual", "3.44.0",
                null, null, null, "main.java.checkerframework..*", null, null, null, null,
                true),
              new ChangePackage("main.java.checkerframework", "org.checkerframework", true)
            ),
          mavenProject("parent",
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
                    <dependencies>
                        <!-- Has transitive dependency on org.checkerframework:checker-qual -->
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <version>31.1-jre</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            ),
            mavenProject("child",
              srcTestJava(
                java(
                  """
                    import main.java.checkerframework.checker.nullness.qual.NonNull;
                    class Foo {}
                    """,
                  """
                    import org.checkerframework.checker.nullness.qual.NonNull;
                    class Foo {}
                    """
                )
              ),
              pomXml(
                """
                  <project>
                      <parent>
                          <groupId>com.mycompany.app</groupId>
                          <artifactId>parent</artifactId>
                          <version>1</version>
                          <relativePath>../pom.xml</relativePath>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>31.1-jre</version>
                              <scope>test</scope>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/5433")
    @Test
    void doNotAddDependencyTransitivelyProvidedByBom() {
        rewriteRun(
          spec -> spec.recipe(new AddDependency("org.springframework", "spring-webmvc", "5.3.31",
            null, null, null, null, null, null, null, null, true)),
          mavenProject(
            "project",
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
                                <groupId>org.springframework.boot</groupId>
                                <artifactId>spring-boot-dependencies</artifactId>
                                <version>2.7.18</version>
                                <type>pom</type>
                                <scope>import</scope>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-web</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void addDependencyToParentPomWhenAggregatingPomIsNotParent() {
        rewriteRun(
          spec -> spec.recipe(new AddDependency(
            "org.hamcrest",
            "hamcrest-junit",
            "2.0.0.0",
            null,
            "test",
            null,
            null,
            null,
            null,
            null,
            null,
            true)),
          mavenProject("my-app-aggregate",
            pomXml(
              """
                <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app-aggregate</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules>
                    <module>project-parent</module>
                    <module>project-child</module>
                  </modules>
                </project>
                """
            )
          ),
          mavenProject("project-parent",
            pomXml(
              """
                <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.1.5</version>
                  </parent>
                </project>
                """,
              """
                <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.1.5</version>
                  </parent>
                  <dependencies>
                    <dependency>
                      <groupId>org.hamcrest</groupId>
                      <artifactId>hamcrest-junit</artifactId>
                      <version>2.0.0.0</version>
                      <scope>test</scope>
                    </dependency>
                  </dependencies>
                </project>
                """
            )
          ),
          mavenProject("my-app-child",
            pomXml(
              """
                <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app-child</artifactId>
                  <version>1</version>
                  <parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app-parent</artifactId>
                    <version>1</version>
                  </parent>
                </project>
                """
            )
          )
        );
    }

    @Test
    void addDependencyToAggregatingPomAndParentPomWhenAggregatingPomIsParent() {
        rewriteRun(
          spec -> spec.recipe(new AddDependency(
            "org.hamcrest",
            "hamcrest-junit",
            "2.0.0.0",
            null,
            "test",
            null,
            null,
            null,
            null,
            null,
            null,
            true)),
          mavenProject("my-app-aggregate",
            pomXml(
              """
                <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app-aggregate</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules>
                    <module>my-app-parent</module>
                    <module>my-app-child</module>
                  </modules>
                </project>
                """,
              """
                <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app-aggregate</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules>
                    <module>my-app-parent</module>
                    <module>my-app-child</module>
                  </modules>
                  <dependencies>
                    <dependency>
                      <groupId>org.hamcrest</groupId>
                      <artifactId>hamcrest-junit</artifactId>
                      <version>2.0.0.0</version>
                      <scope>test</scope>
                    </dependency>
                  </dependencies>
                </project>
                """
            )
          ),
          mavenProject("project-parent",
            pomXml(
              """
                <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app-parent</artifactId>
                  <version>1</version>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.1.5</version>
                  </parent>
                </project>
                """,
              """
                <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app-parent</artifactId>
                  <version>1</version>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.1.5</version>
                  </parent>
                  <dependencies>
                    <dependency>
                      <groupId>org.hamcrest</groupId>
                      <artifactId>hamcrest-junit</artifactId>
                      <version>2.0.0.0</version>
                      <scope>test</scope>
                    </dependency>
                  </dependencies>
                </project>
                """
            )
          ),
          mavenProject("my-app-child",
            pomXml(
              """
                <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app-child</artifactId>
                  <version>1</version>
                  <parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app-aggregate</artifactId>
                    <version>1</version>
                  </parent>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6426")
    @Test
    void handlesSystemScopeToAllowableScopeChange() {
        // Maven rejects a system-scoped dependency without a <systemPath> at model building; the old resolver deferred the failure
        assertThatExceptionOfType(MavenParsingException.class).isThrownBy(() ->
          rewriteRun(
            spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", null, "runtime")),
            mavenProject("project",
              //language=xml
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
                              <version>28.0-jre</version>
                              <scope>system</scope>
                          </dependency>
                      </dependencies>
                  </project>
                  """
              )
            )
          )
        ).withMessage("'dependencies.dependency.systemPath' for com.google.guava:guava:jar is missing.");
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6426")
    @Test
    void handlesVarietyOfPlaceholders() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:28.0-jre", null, "compile")),
          mavenProject("project",
            //language=xml
            pomXml(
              """
                <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <properties>
                        <guava-groupId>com.google.guava</guava-groupId>
                        <guava-artifactId>guava</guava-artifactId>
                        <guava-version>27.0-jre</guava-version>
                    </properties>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>${guava-groupId}</groupId>
                                <artifactId>${guava-artifactId}</artifactId>
                                <version>${guava-version}</version>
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
                        <guava-groupId>com.google.guava</guava-groupId>
                        <guava-artifactId>guava</guava-artifactId>
                        <guava-version>28.0-jre</guava-version>
                    </properties>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>${guava-groupId}</groupId>
                                <artifactId>${guava-artifactId}</artifactId>
                                <version>${guava-version}</version>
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
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6426")
    @Test
    void addDependencyDoesntAddWhenExistingDependencyWithBroaderScope() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", null, "runtime")),
          mavenProject("project",
            //language=xml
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
                            <version>28.0-jre</version>
                            <scope>compile</scope>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6426")
    @Test
    void addDependencyUpgradesScopeAndVersionWhenExistingDependencyHasNarrowerScopeAndLowerVersion() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", null, "compile")),
          mavenProject("project",
            //language=xml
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
                            <version>28.0-jre</version>
                            <scope>runtime</scope>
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
                            <scope>compile</scope>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    // Also showcases that this works with placeholders
    @Issue("https://github.com/openrewrite/rewrite/issues/6426")
    @Test
    void addDependencyUpgradesVersionOnlyWhenExistingDependencyHasEquivalentScopeAndLowerVersion() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", null, "compile")),
          mavenProject("project",
            //language=xml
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
                                <version>${guava-version}</version>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                    <properties>
                        <guava-version>28.0-jre</guava-version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <scope>compile</scope>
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
                                <version>${guava-version}</version>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                    <properties>
                        <guava-version>29.0-jre</guava-version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>com.google.guava</groupId>
                            <artifactId>guava</artifactId>
                            <scope>compile</scope>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void doesNotClobberManagedLatestWithExplicitVersion() {
        // Maven keeps a managed `latest` literal in the effective model, so the recipe replaces it
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre")),
          mavenProject("project",
            //language=xml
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
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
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
          )
        );
    }

    @Test
    void doesNotClobberLatestWithExplicitVersion() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre")),
          mavenProject("project",
            //language=xml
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
                            <version>latest</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6426")
    @Test
    void addDependencyUpgradesScopeOnlyWhenExistingDependencyHasNarrowerScopeAndEqualVersion() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", null, "compile")),
          mavenProject("project",
            //language=xml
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
                            <version>29.0-jre</version>
                            <scope>runtime</scope>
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
                            <scope>compile</scope>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void doesNotDuplicateWhenManagedVersionSatisfiesSemverSelector() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:28.X", "com.google.common.math.IntMath")),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.guava</groupId>
                              <artifactId>guava</artifactId>
                              <version>28.0-jre</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          ),
          mavenProject(
            "server",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            pomXml(
              """
                <project>
                    <parent>
                        <groupId>com.mycompany.app</groupId>
                        <artifactId>my-parent</artifactId>
                        <version>1</version>
                    </parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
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

    @Test
    void addsWhenSameGaExistsWithDifferentClassifier() {
        var addDep = new AddDependency("com.google.guava", "guava", "29.0-jre", null,
          null, true, null, null, "tests", false, null, null);
        rewriteRun(
          spec -> spec.recipe(addDep),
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
                          <version>29.0-jre</version>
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
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>29.0-jre</version>
                          <classifier>tests</classifier>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void doesNotDuplicateWhenChainedAfterChangeDependencyWithSemverSelector() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeDependencyGroupIdAndArtifactId(
              "javax.ws.rs", "javax.ws.rs-api",
              "jakarta.ws.rs", "jakarta.ws.rs-api",
              "3.0.x", null),
            new AddDependency(
              "jakarta.ws.rs", "jakarta.ws.rs-api", "3.0.x", null,
              null, true, null, null, null, false, null, null)
          ),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>jakarta.ws.rs</groupId>
                              <artifactId>jakarta.ws.rs-api</artifactId>
                              <version>3.0.0</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>javax.ws.rs</groupId>
                          <artifactId>javax.ws.rs-api</artifactId>
                          <version>2.1.1</version>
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
                              <groupId>jakarta.ws.rs</groupId>
                              <artifactId>jakarta.ws.rs-api</artifactId>
                              <version>3.0.0</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>jakarta.ws.rs</groupId>
                          <artifactId>jakarta.ws.rs-api</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    @Issue("https://github.com/openrewrite/rewrite/issues/8211")
    void latestPatchWithManagedDependencyDoesNotUpgradeToLatestRelease() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.springframework.boot:spring-boot-starter-actuator:latest.patch", null, null, false)),
          pomXml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.sample</groupId>
                <artifactId>sample</artifactId>
                <version>1.0-SNAPSHOT</version>
                <parent>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-parent</artifactId>
                  <version>3.2.12</version>
                  <relativePath/>
                </parent>
                <dependencies>
                  <dependency>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-actuator</artifactId>
                    <version>3.2.12</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9207")
    @ParameterizedTest
    @ValueSource(strings = {"3.40.0.CR1", "3.40.0.redhat-00001", "3.40.0.Final", "3.40.0", "3.40.0-SNAPSHOT"})
    void latestReleaseKeepsQualifiedBomVersionWhenAddingDependency(String managedVersion, @TempDir Path repository) throws IOException {
        ExecutionContext ctx = managedVersionRepository(repository, managedVersion, "3.40.1");
        rewriteRun(
          spec -> spec
            .recipe(addDependency("com.example:managed-lib:latest.release"))
            .executionContext(ctx),
          pomXml(
            qualifiedBomProject(managedVersion, false),
            qualifiedBomProject(managedVersion, true),
            spec -> spec.beforeRecipe(pom -> assertThat(pom.getMarkers().findFirst(MavenResolutionResult.class)
              .orElseThrow().getPom().getManagedVersion("com.example", "managed-lib", null, null)).isEqualTo(managedVersion))
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9207")
    @ParameterizedTest
    @ValueSource(strings = {"3.40.0.CR1", "3.40.0.redhat-00001", "3.40.0.Final", "3.40.0", "3.40.0-SNAPSHOT"})
    void latestReleaseKeepsQualifiedBomVersionForExistingDependency(String managedVersion, @TempDir Path repository) throws IOException {
        ExecutionContext ctx = managedVersionRepository(repository, managedVersion, "3.40.1");
        rewriteRun(
          spec -> spec
            .recipe(addDependency("com.example:managed-lib:latest.release"))
            .executionContext(ctx),
          pomXml(
            qualifiedBomProject(managedVersion, true),
            spec -> spec.beforeRecipe(pom -> assertThat(pom.getMarkers().findFirst(MavenResolutionResult.class)
              .orElseThrow().getPom().getManagedVersion("com.example", "managed-lib", null, null)).isEqualTo(managedVersion))
          )
        );
    }

    @ParameterizedTest
    @CsvSource({"3.40.1, false", "3.40.1, true", "3.40.x, false", "3.40.x, true"})
    void requestedVersionStillOverridesQualifiedBom(String selector, boolean dependencyPresent, @TempDir Path repository) throws IOException {
        ExecutionContext ctx = managedVersionRepository(repository, "3.40.0.CR1", "3.40.1");
        rewriteRun(
          spec -> spec
            .recipe(addDependency("com.example:managed-lib:" + selector))
            .executionContext(ctx),
          pomXml(
            qualifiedBomProject("3.40.0.CR1", dependencyPresent),
            qualifiedBomProject("3.40.1", true)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void latestReleaseHonorsVersionPatternForManagedVersion(boolean dependencyPresent, @TempDir Path repository) throws IOException {
        ExecutionContext ctx = managedVersionRepository(repository, "3.40.0.CR1", "3.40.1.Final");
        rewriteRun(
          spec -> spec
            .recipe(new AddDependency("com.example", "managed-lib", "latest.release", ".Final", null, true,
              null, null, null, false, null, false))
            .executionContext(ctx),
          pomXml(
            qualifiedBomProject("3.40.0.CR1", dependencyPresent),
            qualifiedBomProject("3.40.1.Final", true)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void latestReleaseKeepsManagedVersionMatchingGlob(boolean dependencyPresent, @TempDir Path repository) throws IOException {
        String managedVersion = "3.40.0+redhat-00001";
        String before = qualifiedBomProject(managedVersion, dependencyPresent);
        ExecutionContext ctx = managedVersionRepository(repository, managedVersion, "3.40.1+redhat-00001");
        rewriteRun(
          spec -> spec
            .recipe(new AddDependency("com.example", "managed-lib", "latest.release", "+redhat*", null, true,
              null, null, null, false, null, false))
            .executionContext(ctx),
          dependencyPresent ? pomXml(before) : pomXml(before, qualifiedBomProject(managedVersion, true))
        );
    }

    @Test
    void latestReleaseStillSelectsReleaseWithoutBom(@TempDir Path repository) throws IOException {
        ExecutionContext ctx = managedVersionRepository(repository, "3.41.0.CR1", "3.40.1", false);
        rewriteRun(
          spec -> spec
            .recipe(new AddDependency("com.example", "managed-lib", "latest.release", null, null, false,
              null, null, null, false, null, false))
            .executionContext(ctx),
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>project</artifactId>
                  <version>1.0</version>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>project</artifactId>
                  <version>1.0</version>
                  <dependencies>
                      <dependency>
                          <groupId>com.example</groupId>
                          <artifactId>managed-lib</artifactId>
                          <version>3.40.1</version>
                      </dependency>
                  </dependencies>
              </project>
              """
          )
        );
    }

    private static String qualifiedBomProject(String managedVersion, boolean dependencyPresent) {
        return """
          <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.example</groupId>
              <artifactId>project</artifactId>
              <version>1.0</version>
              <properties>
                  <bom.version>%s</bom.version>
              </properties>
              <dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.example</groupId>
                          <artifactId>managed-bom</artifactId>
                          <version>${bom.version}</version>
                          <type>pom</type>
                          <scope>import</scope>
                      </dependency>
                  </dependencies>
              </dependencyManagement>
          %s</project>
          """.formatted(managedVersion, dependencyPresent ? """
              <dependencies>
                  <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>managed-lib</artifactId>
                  </dependency>
              </dependencies>
          """ : "");
    }

    private static ExecutionContext managedVersionRepository(Path repository, String managedVersion, String releaseVersion) throws IOException {
        return managedVersionRepository(repository, managedVersion, releaseVersion, true);
    }

    private static ExecutionContext managedVersionRepository(Path repository, String managedVersion, String releaseVersion,
                                                            boolean includeReleaseMetadata) throws IOException {
        for (String version : List.of(managedVersion, releaseVersion)) {
            Path library = repository.resolve("com/example/managed-lib/" + version + "/managed-lib-" + version + ".pom");
            Files.createDirectories(library.getParent());
            Files.writeString(library, """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>managed-lib</artifactId>
                  <version>%s</version>
              </project>
              """.formatted(version));
            try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(
              library.resolveSibling("managed-lib-" + version + ".jar")))) {
                jar.finish();
            }
            Path bom = repository.resolve("com/example/managed-bom/" + version + "/managed-bom-" + version + ".pom");
            Files.createDirectories(bom.getParent());
            Files.writeString(bom, """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>managed-bom</artifactId>
                  <version>%s</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.example</groupId>
                              <artifactId>managed-lib</artifactId>
                              <version>%s</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """.formatted(version, version));
        }
        // A newer release must be available so the broken code actually upgrades the BOM.
        for (String artifact : List.of("managed-lib", "managed-bom")) {
            String releaseMetadata = includeReleaseMetadata ? "<release>" + releaseVersion + "</release>" : "";
            Files.writeString(repository.resolve("com/example/" + artifact + "/maven-metadata-local.xml"), """
              <metadata>
                  <groupId>com.example</groupId>
                  <artifactId>%s</artifactId>
                  <versioning>
                      <latest>%s</latest>
                      %s
                      <versions>
                          <version>%s</version>
                          <version>%s</version>
                      </versions>
                  </versioning>
              </metadata>
              """.formatted(artifact, releaseVersion, releaseMetadata, managedVersion, releaseVersion));
        }
        MavenRepository local = MavenRepository.builder()
          .id("qualified-managed-version")
          .uri(repository.toUri().toString())
          .snapshots(true)
          .knownToExist(true)
          .build();
        return MavenExecutionContextView.view(new InMemoryExecutionContext())
          .setLocalRepository(local)
          .setRepositories(List.of(local))
          .setAddLocalRepository(false)
          .setAddCentralRepository(false);
    }

    private AddDependency addDependency(@SuppressWarnings("SameParameterValue") String gav) {
        return addDependency(gav, null, null, null);
    }

    private AddDependency addDependency(String gav, @Nullable String onlyIfUsing) {
        return addDependency(gav, onlyIfUsing, null, null);
    }

    private AddDependency addDependency(String gav, @Nullable String onlyIfUsing, @SuppressWarnings("SameParameterValue") Boolean acceptTransitive) {
        return addDependency(gav, onlyIfUsing, null, acceptTransitive);
    }

    private AddDependency addDependency(String gav, @Nullable String onlyIfUsing, @Nullable String scope) {
        return addDependency(gav, onlyIfUsing, scope, null);
    }

    private AddDependency addDependency(String gav, @Nullable String onlyIfUsing, @Nullable String scope, @Nullable Boolean acceptTransitive) {
        String[] gavParts = gav.split(":");
        return new AddDependency(gavParts[0], gavParts[1], gavParts[2], null, scope, true, onlyIfUsing, null, null,
          false, null, acceptTransitive);
    }
}
