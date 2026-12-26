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
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.Assertions.pomXml;

class UseParentInferenceTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new UseParentInference());
    }

    @DocumentExample
    @Test
    void useParentInferenceWithDefaultRelativePath() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0</version>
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
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0</version>
                      <relativePath>..</relativePath>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent/>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6226")
    @Test
    void useParentInferenceWithImplicitRelativePath() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0</version>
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
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0</version>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent/>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    @Test
    void useParentInferenceWithRelativePathToThePom() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0</version>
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
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0</version>
                      <relativePath>../pom.xml</relativePath>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent/>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    /**
     * Found by its coordinates, but not where Maven would infer it from.
     */
    @Test
    void noChangeWithImplicitRelativePathToAParentElsewhere() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
              </project>
              """,
            spec -> spec.path("parent/pom.xml")
          ),
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0</version>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("modules/child/pom.xml")
          )
        );
    }

    @Test
    void noChangeWithImplicitRelativePathToAParentInARepository() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-parent</artifactId>
                      <version>3.0.0</version>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    @Test
    void preserveNonDefaultRelativePath() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
              </project>
              """,
            spec -> spec.path("parent/pom.xml")
          ),
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0</version>
                      <relativePath>../../parent</relativePath>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("modules/child/pom.xml")
          )
        );
    }

    @Test
    void preserveEmptyRelativePath() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-parent</artifactId>
                      <version>3.0.0</version>
                      <relativePath/>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """
          )
        );
    }

    @Test
    void noChangeWhenNoParent() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1.0.0</version>
              </project>
              """
          )
        );
    }

    @Test
    void useParentInferenceWithOnlyGroupIdAndArtifactId() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0</version>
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
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0</version>
                      <relativePath>..</relativePath>
                  </parent>
                  <artifactId>child</artifactId>
                  <version>2.0.0</version>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent/>
                  <artifactId>child</artifactId>
                  <version>2.0.0</version>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    @Test
    void useParentInferenceWithComments() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
              </project>
              """,
            spec -> spec.path("pom.xml")
          ),
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <!-- Parent POM -->
                  <parent>
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0</version>
                      <relativePath>..</relativePath>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <!-- Parent POM -->
                  <parent/>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6869")
    @Test
    void parentVersionChangeAfterwards() {
        rewriteRun(
          spec -> spec.recipes(
            new UseParentInference(),
            new ChangeProjectVersion("com.example", "parent", "2.0.0", null)),
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>2.0.0</version>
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
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0</version>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent/>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("child/pom.xml").afterRecipe(pom -> {
                // The next run parses what this one wrote
                List<SourceFile> poms = MavenParser.builder().build().parseInputs(List.of(
                  Parser.Input.fromString(Path.of("pom.xml"), PARENT_2),
                  Parser.Input.fromString(Path.of("child/pom.xml"), pom.printAll())
                ), null, new InMemoryExecutionContext()).toList();
                assertThat(poms.get(1).getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom().getVersion())
                  .isEqualTo("2.0.0");
            })
          )
        );
    }

    private static final String PARENT_2 = """
      <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.example</groupId>
          <artifactId>parent</artifactId>
          <version>2.0.0</version>
          <packaging>pom</packaging>
      </project>
      """;

    @Test
    void laterRecipesSeeAnInferredParent() {
        rewriteRun(
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0.0</version>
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
                      <groupId>com.example</groupId>
                      <artifactId>parent</artifactId>
                      <version>1.0.0</version>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent/>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("child/pom.xml").afterRecipe(pom ->
              assertThat(pom.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
                .getPom().getRequested().getParent().isInferred()).isTrue())
          )
        );
    }
}
