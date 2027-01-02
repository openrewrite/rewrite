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

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.Recipe;
import org.openrewrite.java.JavaParser;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.ResolvedManagedDependency;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.xml.tree.Xml;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.openrewrite.java.Assertions.*;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.test.RewriteTest.toRecipe;

/**
 * A recipe that edits a parent pom changes what its modules inherit, which the rest of the run must see.
 */
class ModulesSeeParentEditsTest implements RewriteTest {

    @Issue("https://github.com/moderneinc/customer-requests/issues/1522")
    @Test
    void managedDependencyRenamedInParentOnly() {
        // The module is not edited, so its new model is not on its marker but is what the next recipe gets
        AtomicReference<MavenResolutionResult> seenByNextRecipe = new AtomicReference<>();
        rewriteRun(
          spec -> spec.recipes(
            new ChangeManagedDependencyGroupIdAndArtifactId("javax.activation", "javax.activation-api",
              "jakarta.activation", "jakarta.activation-api", "2.1.0"),
            toRecipe(() -> new MavenIsoVisitor<>() {
                @Override
                public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                    if (getResolutionResult().getParent() != null) {
                        seenByNextRecipe.set(getResolutionResult());
                    }
                    return document;
                }
            })
          ),
          pomXml(
            parent("", managed("javax.activation", "javax.activation-api", "1.2.0")),
            parent("", managed("jakarta.activation", "jakarta.activation-api", "2.1.0"))
          ),
          mavenProject("child",
            pomXml(child(dependency("javax.activation", "javax.activation-api", "")))
          )
        );
        managesOnlyJakartaActivation(seenByNextRecipe.get());
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/1522")
    @Test
    void dependencyRenamedInParentAndModule() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependencyGroupIdAndArtifactId("javax.activation", "javax.activation-api",
            "jakarta.activation", "jakarta.activation-api", "2.1.0", null)),
          pomXml(
            parent("", managed("javax.activation", "javax.activation-api", "1.2.0")),
            parent("", managed("jakarta.activation", "jakarta.activation-api", "2.1.0"))
          ),
          mavenProject("child",
            pomXml(
              child(dependency("javax.activation", "javax.activation-api", "")),
              child(dependency("jakarta.activation", "jakarta.activation-api", "")),
              spec -> spec.afterRecipe(doc -> managesOnlyJakartaActivation(
                doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()))
            )
          )
        );
    }

    @Test
    void dependencyWithManagedScopeRenamedInParentAndModule() {
        String testScope = "</version>\n        <scope>test</scope>";
        rewriteRun(
          spec -> spec.recipe(new ChangeDependencyGroupIdAndArtifactId("javax.activation", "javax.activation-api",
            "jakarta.activation", "jakarta.activation-api", "2.1.0", null)),
          pomXml(
            parent("", managed("javax.activation", "javax.activation-api", "1.2.0").replace("</version>", testScope)),
            parent("", managed("jakarta.activation", "jakarta.activation-api", "2.1.0").replace("</version>", testScope))
          ),
          mavenProject("child",
            pomXml(
              child(dependency("javax.activation", "javax.activation-api", "")),
              child(dependency("jakarta.activation", "jakarta.activation-api", ""))
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8463")
    @Test
    void moduleEditedAgainAfterDependencyRenamedInParentAndModule() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeDependencyGroupIdAndArtifactId("com.squareup.okhttp3", "mockwebserver", null, "mockwebserver3", "5.1.0", null),
            new RemoveDependency("org.awaitility", "awaitility", null)
          ),
          pomXml(
            parent("", managed("com.squareup.okhttp3", "mockwebserver", "4.12.0")),
            parent("", managed("com.squareup.okhttp3", "mockwebserver3", "5.1.0"))
          ),
          mavenProject("child",
            pomXml(
              child(dependency("com.squareup.okhttp3", "mockwebserver", "") + dependency("org.awaitility", "awaitility", "4.2.0")),
              child(dependency("com.squareup.okhttp3", "mockwebserver3", ""))
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9169")
    @Test
    void addDependencyNoLongerTransitiveAfterPropertyChangeInParent() {
        addQuarkusJacksonAfter(new ChangePropertyValue("quarkus-cxf.version", "3.39.0", null, null),
          parent(property("3.38.0"), managed("io.quarkiverse.cxf", "quarkus-cxf", "${quarkus-cxf.version}")),
          parent(property("3.39.0"), managed("io.quarkiverse.cxf", "quarkus-cxf", "${quarkus-cxf.version}")),
          true);
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9169")
    @Test
    void addDependencyNoLongerTransitiveAfterManagedVersionUpgradeInParent() {
        addQuarkusJacksonAfter(new UpgradeDependencyVersion("io.quarkiverse.cxf", "quarkus-cxf", "3.39.0", null, null, null),
          parent("", managed("io.quarkiverse.cxf", "quarkus-cxf", "3.38.0")),
          parent("", managed("io.quarkiverse.cxf", "quarkus-cxf", "3.39.0")),
          true);
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9169")
    @Test
    void doNotAddDependencyMadeTransitiveByPropertyChangeInParent() {
        addQuarkusJacksonAfter(new ChangePropertyValue("quarkus-cxf.version", "3.38.0", null, null),
          parent(property("3.39.0"), managed("io.quarkiverse.cxf", "quarkus-cxf", "${quarkus-cxf.version}")),
          parent(property("3.38.0"), managed("io.quarkiverse.cxf", "quarkus-cxf", "${quarkus-cxf.version}")),
          false);
    }

    // quarkus-cxf 3.38.0 depends on quarkus-jackson, and 3.39.0 does not
    private void addQuarkusJacksonAfter(Recipe parentEdit, String parentBefore, String parentAfter, boolean added) {
        String quarkusCxf = dependency("io.quarkiverse.cxf", "quarkus-cxf", "");
        rewriteRun(
          spec -> spec
            .parser(JavaParser.fromJavaVersion().classpath("jackson-databind"))
            .recipes(
              parentEdit,
              new AddDependency("io.quarkus", "quarkus-jackson", "3.39.1", null, null, null,
                "com.fasterxml.jackson..*", null, null, null, null, true)
            ),
          pomXml(parentBefore, parentAfter),
          mavenProject("child",
            srcMainJava(
              java(
                """
                  import com.fasterxml.jackson.databind.ObjectMapper;
                  class A {
                      ObjectMapper mapper;
                  }
                  """
              )
            ),
            added ?
              pomXml(child(quarkusCxf), child(quarkusCxf + dependency("io.quarkus", "quarkus-jackson", "3.39.1"))) :
              pomXml(child(quarkusCxf))
          )
        );
    }

    private static void managesOnlyJakartaActivation(MavenResolutionResult result) {
        assertThat(result.getPom().getDependencyManagement())
          .extracting(ResolvedManagedDependency::getGroupId, ResolvedManagedDependency::getArtifactId, ResolvedManagedDependency::getVersion)
          .containsExactly(tuple("jakarta.activation", "jakarta.activation-api", "2.1.0"));
    }

    private static String parent(String properties, String managed) {
        return """
          <project>
            <modelVersion>4.0.0</modelVersion>
            <groupId>com.mycompany.app</groupId>
            <artifactId>parent</artifactId>
            <version>1.0.0</version>
            <packaging>pom</packaging>
            <modules>
              <module>child</module>
            </modules>%s
            <dependencyManagement>
              <dependencies>%s
              </dependencies>
            </dependencyManagement>
          </project>
          """.formatted(properties, managed);
    }

    private static String property(String quarkusCxfVersion) {
        return """

            <properties>
              <quarkus-cxf.version>%s</quarkus-cxf.version>
            </properties>""".formatted(quarkusCxfVersion).indent(2).stripTrailing();
    }

    private static String managed(String groupId, String artifactId, String version) {
        return dependency(groupId, artifactId, version).replace("\n", "\n  ");
    }

    private static String child(String dependencies) {
        return """
          <project>
            <modelVersion>4.0.0</modelVersion>
            <parent>
              <groupId>com.mycompany.app</groupId>
              <artifactId>parent</artifactId>
              <version>1.0.0</version>
            </parent>
            <artifactId>child</artifactId>
            <dependencies>%s
            </dependencies>
          </project>
          """.formatted(dependencies);
    }

    private static String dependency(String groupId, String artifactId, String version) {
        return "\n    <dependency>" +
               "\n      <groupId>" + groupId + "</groupId>" +
               "\n      <artifactId>" + artifactId + "</artifactId>" +
               (version.isEmpty() ? "" : "\n      <version>" + version + "</version>") +
               "\n    </dependency>";
    }
}
