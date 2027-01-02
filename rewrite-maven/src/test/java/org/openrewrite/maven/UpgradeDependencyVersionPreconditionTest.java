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
package org.openrewrite.maven;

import org.junit.jupiter.api.Test;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.maven.Assertions.pomXml;

/**
 * The precondition only applies to some modules, and the version is declared in their parent.
 */
class UpgradeDependencyVersionPreconditionTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.expectedCyclesThatMakeChanges(1);
    }

    @Test
    void parentPropertyOfTheOnlyModule() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeCaffeineWhereItIsUsed(), "org.example.UpgradeWhereUsed"),
          mavenProject("parent",
            pomXml("""
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <modules>
                    <module>a</module>
                    <module>b</module>
                </modules>
                <properties>
                    <caffeine.version>2.8.8</caffeine.version>
                </properties>
            </project>
            """, """
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <modules>
                    <module>a</module>
                    <module>b</module>
                </modules>
                <properties>
                    <caffeine.version>2.9.3</caffeine.version>
                </properties>
            </project>
            """),
            mavenProject("a", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>a</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.github.ben-manes.caffeine</groupId>
                        <artifactId>caffeine</artifactId>
                        <version>${caffeine.version}</version>
                    </dependency>
                </dependencies>
            </project>
            """)),
            mavenProject("b", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>b</artifactId>
            </project>
            """)))
        );
    }

    @Test
    void parentPropertyThatAnotherModuleUsesToo() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeCaffeineWhereGuavaIsUsed(), "org.example.UpgradeWhereUsed"),
          mavenProject("parent",
            pomXml("""
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <modules>
                    <module>a</module>
                    <module>b</module>
                </modules>
                <properties>
                    <caffeine.version>2.8.8</caffeine.version>
                </properties>
            </project>
            """),
            mavenProject("a", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>a</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.github.ben-manes.caffeine</groupId>
                        <artifactId>caffeine</artifactId>
                        <version>${caffeine.version}</version>
                    </dependency>
                    <dependency>
                        <groupId>com.google.guava</groupId>
                        <artifactId>guava</artifactId>
                        <version>31.0-jre</version>
                    </dependency>
                </dependencies>
            </project>
            """, """
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>a</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.github.ben-manes.caffeine</groupId>
                        <artifactId>caffeine</artifactId>
                        <version>2.9.3</version>
                    </dependency>
                    <dependency>
                        <groupId>com.google.guava</groupId>
                        <artifactId>guava</artifactId>
                        <version>31.0-jre</version>
                    </dependency>
                </dependencies>
            </project>
            """)),
            mavenProject("b", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>b</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.github.ben-manes.caffeine</groupId>
                        <artifactId>caffeine</artifactId>
                        <version>${caffeine.version}</version>
                    </dependency>
                </dependencies>
            </project>
            """)))
        );
    }

    @Test
    void versionManagedByTheParentForTheOnlyModule() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeCaffeineWhereItIsUsed(), "org.example.UpgradeWhereUsed"),
          mavenProject("parent",
            pomXml("""
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <modules>
                    <module>a</module>
                    <module>b</module>
                </modules>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.github.ben-manes.caffeine</groupId>
                            <artifactId>caffeine</artifactId>
                            <version>2.8.8</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            </project>
            """, """
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <modules>
                    <module>a</module>
                    <module>b</module>
                </modules>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.github.ben-manes.caffeine</groupId>
                            <artifactId>caffeine</artifactId>
                            <version>2.9.3</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            </project>
            """),
            mavenProject("a", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>a</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.github.ben-manes.caffeine</groupId>
                        <artifactId>caffeine</artifactId>
                    </dependency>
                </dependencies>
            </project>
            """)),
            mavenProject("b", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>b</artifactId>
            </project>
            """)))
        );
    }

    @Test
    void propertyManagedByTheParentForTheOnlyModule() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeCaffeineWhereItIsUsed(), "org.example.UpgradeWhereUsed"),
          mavenProject("parent",
            pomXml("""
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <modules>
                    <module>a</module>
                    <module>b</module>
                </modules>
                <properties>
                    <caffeine.version>2.8.8</caffeine.version>
                </properties>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.github.ben-manes.caffeine</groupId>
                            <artifactId>caffeine</artifactId>
                            <version>${caffeine.version}</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            </project>
            """, """
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <modules>
                    <module>a</module>
                    <module>b</module>
                </modules>
                <properties>
                    <caffeine.version>2.9.3</caffeine.version>
                </properties>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.github.ben-manes.caffeine</groupId>
                            <artifactId>caffeine</artifactId>
                            <version>${caffeine.version}</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            </project>
            """),
            mavenProject("a", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>a</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.github.ben-manes.caffeine</groupId>
                        <artifactId>caffeine</artifactId>
                    </dependency>
                </dependencies>
            </project>
            """)),
            mavenProject("b", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>b</artifactId>
            </project>
            """)))
        );
    }

    @Test
    void versionManagedByTheParentThatAnotherModuleUsesToo() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeCaffeineWhereGuavaIsUsed(), "org.example.UpgradeWhereUsed")
            .expectedCyclesThatMakeChanges(0),
          mavenProject("parent",
            pomXml("""
            <project>
                <groupId>com.example</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
                <packaging>pom</packaging>
                <modules>
                    <module>a</module>
                    <module>b</module>
                </modules>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.github.ben-manes.caffeine</groupId>
                            <artifactId>caffeine</artifactId>
                            <version>2.8.8</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            </project>
            """),
            mavenProject("a", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>a</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.github.ben-manes.caffeine</groupId>
                        <artifactId>caffeine</artifactId>
                    </dependency>
                    <dependency>
                        <groupId>com.google.guava</groupId>
                        <artifactId>guava</artifactId>
                        <version>31.0-jre</version>
                    </dependency>
                </dependencies>
            </project>
            """)),
            mavenProject("b", pomXml("""
            <project>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                </parent>
                <artifactId>b</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.github.ben-manes.caffeine</groupId>
                        <artifactId>caffeine</artifactId>
                    </dependency>
                </dependencies>
            </project>
            """)))
        );
    }

    private static String upgradeCaffeineWhereItIsUsed() {
        return """
          type: specs.openrewrite.org/v1beta/recipe
          name: org.example.UpgradeWhereUsed
          displayName: Upgrade where used
          description: Upgrade where used.
          preconditions:
            - org.openrewrite.maven.search.ModuleHasDependency:
                groupIdPattern: com.github.ben-manes.caffeine
                artifactIdPattern: "caffeine"
          recipeList:
            - org.openrewrite.maven.UpgradeDependencyVersion:
                groupId: com.github.ben-manes.caffeine
                artifactId: "caffeine"
                newVersion: 2.9.x
          """;
    }

    private static String upgradeCaffeineWhereGuavaIsUsed() {
        return """
          type: specs.openrewrite.org/v1beta/recipe
          name: org.example.UpgradeWhereUsed
          displayName: Upgrade where used
          description: Upgrade where used.
          preconditions:
            - org.openrewrite.maven.search.ModuleHasDependency:
                groupIdPattern: com.google.guava
                artifactIdPattern: "guava"
          recipeList:
            - org.openrewrite.maven.UpgradeDependencyVersion:
                groupId: com.github.ben-manes.caffeine
                artifactId: "caffeine"
                newVersion: 2.9.x
          """;
    }
}
