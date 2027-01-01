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
package org.openrewrite.maven.internal;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.Parser;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.maven.ChangeProjectVersion;
import org.openrewrite.maven.ChangePropertyValue;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.MavenVisitor;
import org.openrewrite.maven.RemoveDependency;
import org.openrewrite.maven.UpgradeParentVersion;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Parent;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.tree.ParseError;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.test.RewriteTest.toRecipe;

@Issue("https://github.com/openrewrite/rewrite/issues/6869")
class ParentInferenceTest implements RewriteTest {

    private static final String PARENT = """
      <project>
          <modelVersion>4.1.0</modelVersion>
          <groupId>com.example</groupId>
          <artifactId>parent</artifactId>
          <version>1.0.0</version>
          <packaging>pom</packaging>
          <properties>
              <guava.version>29.0-jre</guava.version>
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
      """;

    private static final String MIDDLE = """
      <project>
          <modelVersion>4.1.0</modelVersion>
          <parent/>
          <artifactId>middle</artifactId>
          <packaging>pom</packaging>
      </project>
      """;

    private static String child(String parent) {
        return """
          <project>
              <modelVersion>4.1.0</modelVersion>
              %s
              <artifactId>child</artifactId>
              <dependencies>
                  <dependency>
                      <groupId>com.google.guava</groupId>
                      <artifactId>guava</artifactId>
                  </dependency>
              </dependencies>
          </project>
          """.formatted(parent);
    }

    private static String guava(MavenResolutionResult model) {
        return model.getDependencies().get(Scope.Compile).stream()
          .filter(d -> "guava".equals(d.getArtifactId())).findFirst().orElseThrow().getVersion();
    }

    private static List<SourceFile> parse(String... pathsAndPoms) {
        List<Parser.Input> inputs = Stream.iterate(0, i -> i < pathsAndPoms.length, i -> i + 2)
          .map(i -> Parser.Input.fromString(Path.of(pathsAndPoms[i]), pathsAndPoms[i + 1])).collect(toList());
        return MavenParser.builder().build().parseInputs(inputs, null, new InMemoryExecutionContext(t -> {
        })).collect(toList());
    }

    private static MavenResolutionResult model(SourceFile pom) {
        return pom.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "<parent/>",
      "<parent><relativePath>..</relativePath></parent>",
      "<parent><groupId>com.example</groupId><artifactId>parent</artifactId></parent>",
      "<parent><artifactId>parent</artifactId><version>1.0.0</version><relativePath>../pom.xml</relativePath></parent>",
    })
    void inheritsFromTheInferredParent(String parent) {
        rewriteRun(
          pomXml(PARENT, spec -> spec.path("pom.xml")),
          pomXml(child(parent), spec -> spec.path("child/pom.xml").afterRecipe(pom -> {
              MavenResolutionResult model = model(pom);
              assertThat(model.getPom().getGav().toString()).isEqualTo("com.example:child:1.0.0");
              assertThat(model.getParent()).isNotNull();
              assertThat(model.parentPomIsProjectPom()).isTrue();
              assertThat(guava(model)).isEqualTo("29.0-jre");
              assertThat(pom.printAll()).contains(parent);
          }))
        );
    }

    @Test
    void inferredParentOfAnInferredParent() {
        List<SourceFile> poms = parse("middle/child/pom.xml", child("<parent/>"), "middle/pom.xml", MIDDLE, "pom.xml", PARENT);
        assertThat(poms).extracting(pom -> pom.getSourcePath().toString().replace('\\', '/'))
          .containsExactly("middle/child/pom.xml", "middle/pom.xml", "pom.xml");
        assertThat(guava(model(poms.get(0)))).isEqualTo("29.0-jre");
        assertThat(model(poms.get(0)).getParent().getParent().getPom().getArtifactId()).isEqualTo("parent");
    }

    @Test
    void parentWithACiFriendlyVersion() {
        List<SourceFile> poms = parse(
          "pom.xml", PARENT.replace("<version>1.0.0</version>", "<version>${revision}</version>")
            .replace("<properties>", "<properties>\n        <revision>2.0.0</revision>"),
          "child/pom.xml", child("<parent/>"));
        assertThat(model(poms.get(1)).getPom().getVersion()).isEqualTo("2.0.0");
        assertThat(model(poms.get(1)).getParent()).isNotNull();
        assertThat(guava(model(poms.get(1)))).isEqualTo("29.0-jre");
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "<parent><relativePath/></parent>",
      "<parent><relativePath>../elsewhere</relativePath></parent>",
      "<parent><artifactId>other</artifactId></parent>",
    })
    void noMatchingPomAtTheRelativePath(String parent) {
        List<SourceFile> poms = parse("pom.xml", PARENT, "child/pom.xml",
          child(parent).replace("<artifactId>child</artifactId>", "<groupId>com.example</groupId><artifactId>child</artifactId><version>1</version>"));
        assertThat(poms).hasSize(2);
        // Poms that fail to parse are listed first
        assertThat(poms.get(0)).isInstanceOf(ParseError.class);
        assertThat(poms.get(0).printAll()).contains(parent);
        assertThat(model(poms.get(1))).isNotNull();
    }

    @Test
    void editToTheModule() {
        rewriteRun(
          spec -> spec.recipe(new RemoveDependency("com.google.guava", "guava", null)),
          pomXml(PARENT, spec -> spec.path("pom.xml")),
          pomXml(child("<parent/>"), """
            <project>
                <modelVersion>4.1.0</modelVersion>
                <parent/>
                <artifactId>child</artifactId>
            </project>
            """, spec -> spec.path("child/pom.xml").afterRecipe(pom ->
              assertThat(model(pom).getDependencies().get(Scope.Compile)).isEmpty()))
        );
    }

    @Test
    void editToTheParent() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangePropertyValue("guava.version", "30.0-jre", null, null),
            moduleSees("com.example:child:1.0.0", "30.0-jre")),
          pomXml(PARENT, PARENT.replace("29.0-jre", "30.0-jre"), spec -> spec.path("pom.xml")),
          pomXml(child("<parent/>"), spec -> spec.path("child/pom.xml"))
        );
    }

    @Test
    void newVersionOfTheParent() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeProjectVersion("com.example", "parent", "2.0.0", null),
            new ChangePropertyValue("guava.version", "30.0-jre", null, null),
            moduleSees("com.example:child:2.0.0", "30.0-jre")),
          pomXml(PARENT, PARENT.replace("29.0-jre", "30.0-jre").replace(">1.0.0<", ">2.0.0<"), spec -> spec.path("pom.xml")),
          pomXml(child("<parent/>"), spec -> spec.path("child/pom.xml"))
        );
    }

    @Test
    void newVersionOfTheParentsParent() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeProjectVersion("com.example", "parent", "2.0.0", null),
            moduleSees("com.example:child:2.0.0", "29.0-jre")),
          pomXml(PARENT, PARENT.replace(">1.0.0<", ">2.0.0<"), spec -> spec.path("pom.xml")),
          pomXml(MIDDLE, spec -> spec.path("middle/pom.xml")),
          pomXml(child("<parent/>"), spec -> spec.path("middle/child/pom.xml"))
        );
    }

    private static Recipe moduleSees(String gav, String guavaVersion) {
        return toRecipe(() -> new MavenVisitor<>() {
            @Override
            public Xml visitDocument(Xml.Document document, ExecutionContext ctx) {
                MavenResolutionResult model = getResolutionResult();
                if ("child".equals(model.getPom().getArtifactId())) {
                    assertThat(model.getPom().getGav().toString()).isEqualTo(gav);
                    assertThat(guava(model)).isEqualTo(guavaVersion);
                }
                return document;
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"<parent/>", "<parent><groupId>com.example</groupId><artifactId>parent</artifactId></parent>"})
    void parentUpgradeLeavesItAlone(String parent) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeParentVersion("com.example", "parent", "2.0.0", null, null)),
          pomXml(PARENT, spec -> spec.path("pom.xml")),
          pomXml(child(parent), spec -> spec.path("child/pom.xml"))
        );
    }

    @Test
    void readsAParentSavedBeforeInference() throws Exception {
        ObjectMapper mapper = new ObjectMapper().registerModule(new ParameterNamesModule());
        String saved = """
          {"gav":{"@ref":1,"groupId":"com.example","artifactId":"parent","version":"1.0.0"},"relativePath":"../pom.xml"}
          """;
        Parent parent = mapper.readValue(saved, Parent.class);
        assertThat(parent).isEqualTo(new Parent(new GroupArtifactVersion("com.example", "parent", "1.0.0"), "../pom.xml"));

        Parent inferred = parent.withInferred(true);
        assertThat(mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
          .readValue(mapper.writeValueAsString(inferred), Parent.class)).isEqualTo(inferred);
    }
}
