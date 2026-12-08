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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import static java.util.Collections.singletonList;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.maven.Assertions.pomXml;

/**
 * Several recipes changing poms in a row, as in a migration composed of upgrades. Spring Cloud manages
 * {@code org.springframework.security:spring-security-rsa} at 1.0.12.RELEASE in 2022.0.5 and 1.1.3 in 2023.0.2, and
 * 2025.1.4 no longer manages it. Spring Boot 4.2.0-RC1 no longer manages janino, which 4.1.0 manages at 3.1.12.
 */
class RetainVersionsCompositeTest implements RewriteTest {

    private static UpgradeDependencyVersion upgradeBoot(String version, String retain) {
        return new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies",
          version, null, true, singletonList(retain));
    }

    private static UpgradeDependencyVersion upgradeCloud(String version) {
        return upgradeCloud(version, "org.springframework.security:spring-security-rsa");
    }

    private static UpgradeDependencyVersion upgradeCloud(String version, String retain) {
        return new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies",
          version, null, true, singletonList(retain));
    }

    private static String cloudParent(String cloudVersion, String managed) {
        return parent(cloudVersion, managed).replace("org.springframework.boot", "org.springframework.cloud")
          .replace("spring-boot-dependencies", "spring-cloud-dependencies");
    }

    private static String parent(String bootVersion, String managed) {
        return """
          <project>
            <modelVersion>4.0.0</modelVersion>
            <groupId>org.example</groupId>
            <artifactId>parent</artifactId>
            <version>1.0</version>
            <packaging>pom</packaging>
            <dependencyManagement>
              <dependencies>
          %s      <dependency>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-dependencies</artifactId>
                  <version>%s</version>
                  <type>pom</type>
                  <scope>import</scope>
                </dependency>
              </dependencies>
            </dependencyManagement>
          </project>
          """.formatted(managed, bootVersion);
    }

    private static String managed(String groupId, String artifactId, String version) {
        return """
                <dependency>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                </dependency>
          """.formatted(groupId, artifactId, version);
    }

    private static String testManaged(String groupId, String artifactId, String version) {
        return managed(groupId, artifactId, version).replace("</version>\n", "</version>\n        <scope>test</scope>\n");
    }

    private static String child(String imports, String dependencies) {
        return """
          <project>
            <modelVersion>4.0.0</modelVersion>
            <parent>
              <groupId>org.example</groupId>
              <artifactId>parent</artifactId>
              <version>1.0</version>
            </parent>
            <artifactId>child</artifactId>
          %s  <dependencies>
          %s  </dependencies>
          </project>
          """.formatted(imports, dependencies);
    }

    private static String imports(String groupId, String artifactId, String version) {
        return """
            <dependencyManagement>
              <dependencies>
                <dependency>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                  <type>pom</type>
                  <scope>import</scope>
                </dependency>
              </dependencies>
            </dependencyManagement>
          """.formatted(groupId, artifactId, version);
    }

    private static String dependency(String groupId, String artifactId, String version) {
        return """
              <dependency>
                <groupId>%s</groupId>
                <artifactId>%s</artifactId>
          %s    </dependency>
          """.formatted(groupId, artifactId, version == null ? "" : "      <version>" + version + "</version>\n");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameBomUpgradedTwiceRetainsVersionFromIntermediateBom(boolean childFirst) {
        SourceSpecs parent = pomXml(cloudParent("2022.0.5", ""),
          cloudParent("2025.1.4", managed("org.springframework.security", "spring-security-rsa", "1.1.3")));
        SourceSpecs child = mavenProject("child",
          pomXml(child("", dependency("org.springframework.security", "spring-security-rsa", null))));
        rewriteRun(
          spec -> spec.recipes(upgradeCloud("2023.0.2"), upgradeCloud("2025.1.4")),
          childFirst ? new SourceSpecs[]{child, parent} : new SourceSpecs[]{parent, child}
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void childReimportingBomUpgradedTwiceRetainsVersionFromIntermediateBom(boolean childFirst) {
        String cloudImport = imports("org.springframework.cloud", "spring-cloud-dependencies", "2022.0.5");
        SourceSpecs parent = pomXml(cloudParent("2022.0.5", ""), cloudParent("2025.1.4", ""));
        SourceSpecs child = mavenProject("child",
          pomXml(child(cloudImport, dependency("org.springframework.security", "spring-security-rsa", null)),
            child(cloudImport.replace("2022.0.5", "2025.1.4"), dependency("org.springframework.security", "spring-security-rsa", "1.1.3"))));
        rewriteRun(
          spec -> spec.recipes(upgradeCloud("2023.0.2"), upgradeCloud("2025.1.4")),
          childFirst ? new SourceSpecs[]{child, parent} : new SourceSpecs[]{parent, child}
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void versionRemovedByEarlierRecipeIsRetained(boolean childFirst) {
        SourceSpecs parent = pomXml(parent("4.1.0", ""), parent("4.2.0-RC1", ""));
        SourceSpecs child = mavenProject("child", pomXml(child("", dependency("org.codehaus.janino", "janino", "3.1.12"))));
        rewriteRun(
          // A second cycle would remove the version again: the child's model still has its parent as parsed, which
          // manages janino, as a module's model is not refreshed when its parent changes
          spec -> spec.cycles(1).expectedCyclesThatMakeChanges(1).recipes(new RemoveRedundantDependencyVersions(null, null, null, null),
            upgradeBoot("4.2.0-RC1", "org.codehaus.janino:*")),
          childFirst ? new SourceSpecs[]{child, parent} : new SourceSpecs[]{parent, child}
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void twoBomsUpgradedInARow(boolean childFirst) {
        String cloudImport = imports("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.2");
        String dependencies = dependency("org.codehaus.janino", "janino", null) +
                              dependency("org.springframework.security", "spring-security-rsa", null);
        SourceSpecs parent = pomXml(parent("4.1.0", ""),
          parent("4.2.0-RC1", managed("org.codehaus.janino", "janino", "3.1.12")));
        SourceSpecs child = mavenProject("child",
          pomXml(child(cloudImport, dependencies),
            child(cloudImport.replace("2023.0.2", "2025.1.4"), dependency("org.codehaus.janino", "janino", null) +
                                                              dependency("org.springframework.security", "spring-security-rsa", "1.1.3"))));
        rewriteRun(
          spec -> spec.recipes(upgradeBoot("4.2.0-RC1", "org.codehaus.janino:*"),
            new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies",
              "2025.1.4", null, true, singletonList("org.springframework.security:spring-security-rsa"))),
          childFirst ? new SourceSpecs[]{child, parent} : new SourceSpecs[]{parent, child}
        );
    }

    // 2023.0.2 drops hoverfly-java, which 2022.0.5 manages at 0.13.0
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eachUpgradeInAChainDropsADifferentDependency(boolean childFirst) {
        SourceSpecs parent = pomXml(cloudParent("2022.0.5", ""),
          cloudParent("2025.1.4", managed("org.springframework.security", "spring-security-rsa", "1.1.3") +
                                  testManaged("io.specto", "hoverfly-java", "0.13.0")));
        String dependencies = dependency("io.specto", "hoverfly-java", null) +
                              dependency("org.springframework.security", "spring-security-rsa", null);
        SourceSpecs child = mavenProject("child", pomXml(child("", dependencies)));
        rewriteRun(
          spec -> spec.recipes(upgradeCloud("2023.0.2", "io.specto:*"), upgradeCloud("2025.1.4")),
          childFirst ? new SourceSpecs[]{child, parent} : new SourceSpecs[]{parent, child}
        );
    }

    // child1 gets spring-security-rsa 1.0.12.RELEASE from spring-cloud-commons-dependencies 4.0.5, so the parent can't
    // pin it for child2
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eachUpgradeInAChainDropsADifferentDependencyPinnedInAModule(boolean childFirst) {
        SourceSpecs parent = pomXml(cloudParent("2022.0.5", ""),
          cloudParent("2025.1.4", testManaged("io.specto", "hoverfly-java", "0.13.0")));
        String rsa = dependency("org.springframework.security", "spring-security-rsa", null);
        SourceSpecs child1 = mavenProject("child1", pomXml(
          child(imports("org.springframework.cloud", "spring-cloud-commons-dependencies", "4.0.5"), rsa)
            .replace("<artifactId>child</artifactId>", "<artifactId>child1</artifactId>")));
        String child2Pom = child("", dependency("io.specto", "hoverfly-java", null) + rsa)
          .replace("<artifactId>child</artifactId>", "<artifactId>child2</artifactId>");
        SourceSpecs child2 = mavenProject("child2", pomXml(child2Pom,
          child2Pom.replace(rsa, dependency("org.springframework.security", "spring-security-rsa", "1.1.3"))));
        rewriteRun(
          spec -> spec.recipes(upgradeCloud("2023.0.2", "io.specto:*"), upgradeCloud("2025.1.4")),
          childFirst ? new SourceSpecs[]{child1, child2, parent} : new SourceSpecs[]{parent, child1, child2}
        );
    }
}
