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
package org.openrewrite.maven.trait;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.maven.ChangePropertyValue;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.xml.tree.Xml;

import static org.openrewrite.maven.Assertions.pomXml;

class MavenDependencyTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(RewriteTest.toRecipe(() -> new MavenDependency.Matcher().asVisitor(dep ->
          SearchResult.found(dep.getTree(), dep.getResolvedDependency().getGav().toString()))));
    }

    @DocumentExample
    @Test
    void dependency() {
        rewriteRun(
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
                    <version>28.2-jre</version>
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
                  <!--~~(com.google.guava:guava:28.2-jre)~~>--><dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>28.2-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void dependencyWithScopeFromDependencyManagement() {
        rewriteRun(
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
                      <version>5.7.1</version>
                      <scope>test</scope>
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
                      <version>5.7.1</version>
                      <scope>test</scope>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <!--~~(org.junit.jupiter:junit-jupiter-api:5.7.1)~~>--><dependency>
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
    void pluginDependenciesAndProcessorPathsOnlyWhenAsked() {
        rewriteRun(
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
                    <version>28.2-jre</version>
                  </dependency>
                </dependencies>
                <build>
                  <plugins>
                    <plugin>
                      <artifactId>maven-compiler-plugin</artifactId>
                      <configuration>
                        <annotationProcessorPaths>
                          <path>
                            <groupId>org.projectlombok</groupId>
                            <artifactId>lombok</artifactId>
                            <version>1.18.30</version>
                          </path>
                        </annotationProcessorPaths>
                      </configuration>
                      <dependencies>
                        <dependency>
                          <groupId>org.ow2.asm</groupId>
                          <artifactId>asm</artifactId>
                          <version>9.7</version>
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
                <dependencies>
                  <!--~~(com.google.guava:guava:28.2-jre)~~>--><dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>28.2-jre</version>
                  </dependency>
                </dependencies>
                <build>
                  <plugins>
                    <plugin>
                      <artifactId>maven-compiler-plugin</artifactId>
                      <configuration>
                        <annotationProcessorPaths>
                          <path>
                            <groupId>org.projectlombok</groupId>
                            <artifactId>lombok</artifactId>
                            <version>1.18.30</version>
                          </path>
                        </annotationProcessorPaths>
                      </configuration>
                      <dependencies>
                        <dependency>
                          <groupId>org.ow2.asm</groupId>
                          <artifactId>asm</artifactId>
                          <version>9.7</version>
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
    void pluginDependenciesAndProcessorPaths() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new MavenDependency.Matcher()
            .pluginDependencies()
            .annotationProcessorPaths()
            .asVisitor(dep -> SearchResult.found(dep.getTree(),
              (dep.isPluginDependency() ? "plugin dependency " :
                dep.isAnnotationProcessorPath() ? "processor path " : "") +
              dep.getResolvedDependency().getGav() + (dep.isResolved() ? "" : ", declared only"))))),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                  <lombok.version>1.18.30</lombok.version>
                </properties>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>28.2-jre</version>
                  </dependency>
                </dependencies>
                <build>
                  <plugins>
                    <plugin>
                      <artifactId>maven-compiler-plugin</artifactId>
                      <configuration>
                        <annotationProcessorPaths>
                          <path>
                            <groupId>org.projectlombok</groupId>
                            <artifactId>lombok</artifactId>
                            <version>${lombok.version}</version>
                          </path>
                        </annotationProcessorPaths>
                      </configuration>
                      <dependencies>
                        <dependency>
                          <groupId>org.ow2.asm</groupId>
                          <artifactId>asm</artifactId>
                          <version>9.7</version>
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
                  <lombok.version>1.18.30</lombok.version>
                </properties>
                <dependencies>
                  <!--~~(com.google.guava:guava:28.2-jre)~~>--><dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>28.2-jre</version>
                  </dependency>
                </dependencies>
                <build>
                  <plugins>
                    <plugin>
                      <artifactId>maven-compiler-plugin</artifactId>
                      <configuration>
                        <annotationProcessorPaths>
                          <!--~~(processor path org.projectlombok:lombok:1.18.30, declared only)~~>--><path>
                            <groupId>org.projectlombok</groupId>
                            <artifactId>lombok</artifactId>
                            <version>${lombok.version}</version>
                          </path>
                        </annotationProcessorPaths>
                      </configuration>
                      <dependencies>
                        <!--~~(plugin dependency org.ow2.asm:asm:9.7, declared only)~~>--><dependency>
                          <groupId>org.ow2.asm</groupId>
                          <artifactId>asm</artifactId>
                          <version>9.7</version>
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
    void declaredVersionAndItsProperty() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new MavenDependency.Matcher().asVisitor(dep ->
            SearchResult.found(dep.getTree(), "declares " + dep.getDeclaredVersion() + " in property " +
              dep.getVersionProperty() + ", resolves " + dep.getVersion())))),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                  <guava.version>28.2-jre</guava.version>
                </properties>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>${guava.version}</version>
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
                  <guava.version>28.2-jre</guava.version>
                </properties>
                <dependencies>
                  <!--~~(declares ${guava.version} in property guava.version, resolves 28.2-jre)~~>--><dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>${guava.version}</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void relocatedDependencyMatchesWhatThePomDeclares() {
        // mysql:mysql-connector-java relocates to com.mysql:mysql-connector-j
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new MavenDependency.Matcher()
            .groupId("mysql")
            .artifactId("mysql-connector-java")
            .asVisitor(dep -> SearchResult.found(dep.getTree(), dep.getResolvedDependency().getGav().toString())))),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>mysql</groupId>
                    <artifactId>mysql-connector-java</artifactId>
                    <version>8.0.33</version>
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
                  <!--~~(com.mysql:mysql-connector-j:8.0.33)~~>--><dependency>
                    <groupId>mysql</groupId>
                    <artifactId>mysql-connector-java</artifactId>
                    <version>8.0.33</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void withDeclaredVersionAddsAVersion() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new MavenDependency.Matcher().asVisitor(dep ->
            dep.getDeclaredVersion() == null ? dep.withDeclaredVersion("29.0-jre").getTree() : dep.getTree()))),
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
                      <version>28.2-jre</version>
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
                      <version>28.2-jre</version>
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
    void withDeclaredVersionReplacesThePropertyReference() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new MavenDependency.Matcher().asVisitor(dep ->
            dep.withDeclaredVersion("29.0-jre").getTree()))),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                  <guava.version>28.2-jre</guava.version>
                </properties>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>${guava.version}</version>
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
                  <guava.version>28.2-jre</guava.version>
                </properties>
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
    void removeVersion() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new MavenDependency.Matcher().asVisitor(dep ->
            dep.removeVersion().getTree()))),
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
                      <version>28.2-jre</version>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>28.2-jre</version>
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
                      <version>28.2-jre</version>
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
    void laterDeclarationOfTheSameDependencyWins() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new MavenDependency.Matcher().asVisitor(dep ->
            SearchResult.found(dep.getTree(), dep.isResolved() ? "resolved " + dep.getVersion() : "overridden")))),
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
                  <!--~~(overridden)~~>--><dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>25.0-jre</version>
                  </dependency>
                  <!--~~(resolved 23.0)~~>--><dependency>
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
    void childSeesItsParentsEditFromEarlierInTheRun() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangePropertyValue("guava.version", "30.1-jre", false, false),
            RewriteTest.toRecipe(() -> new MavenDependency.Matcher().asVisitor(dep ->
              SearchResult.found(dep.getTree(), dep.getResolvedDependency().getGav().toString())))),
          pomXml(PARENT, PARENT.replace("29.0-jre", "30.1-jre")),
          pomXml(
            CHILD,
            CHILD.replace("<dependency>", "<!--~~(com.google.guava:guava:30.1-jre)~~>--><dependency>"),
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    @Test
    void mavenVisitorAndTraitSeeTheSameModel() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangePropertyValue("guava.version", "30.1-jre", false, false),
            RewriteTest.toRecipe(() -> new MavenIsoVisitor<>() {
                @Override
                public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                    Xml.Tag t = super.visitTag(tag, ctx);
                    return new MavenDependency.Matcher().get(getCursor())
                      .map(dep -> SearchResult.found(t, dep.getVersion() + " " + findDependency(t).getVersion()))
                      .orElse(t);
                }
            })),
          pomXml(PARENT, PARENT.replace("29.0-jre", "30.1-jre")),
          pomXml(
            CHILD,
            CHILD.replace("<dependency>", "<!--~~(30.1-jre 30.1-jre)~~>--><dependency>"),
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    private static final String PARENT = """
      <project>
        <groupId>com.mycompany.app</groupId>
        <artifactId>parent</artifactId>
        <version>1</version>
        <packaging>pom</packaging>
        <modules>
          <module>child</module>
        </modules>
        <properties>
          <guava.version>29.0-jre</guava.version>
        </properties>
      </project>
      """;

    private static final String CHILD = """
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
      """;
}
