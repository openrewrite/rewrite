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
package org.openrewrite.maven.trait;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.test.RewriteTest.toRecipe;

class MavenParentTest implements RewriteTest {
    private static final String POM = """
      <project>
        %s<parent>
          <groupId>org.springframework.boot</groupId>
          <artifactId>spring-boot-starter-parent</artifactId>
          <version>%s</version>%s
        </parent>
        <artifactId>my-app</artifactId>
      </project>
      """;

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(toRecipe(() -> new MavenParent.Matcher().asVisitor(parent -> SearchResult.found(parent.getTree(),
          parent.getGroupId() + ":" + parent.getArtifactId() + ":" + parent.getVersion() +
          " at '" + parent.getRelativePath() + "'"))));
    }

    @DocumentExample
    @Test
    void parentFromARepository() {
        rewriteRun(
          pomXml(
            """
              <project>
                <parent>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-parent</artifactId>
                  <version>2.5.0</version>
                  <relativePath/>
                </parent>
                <artifactId>my-app</artifactId>
              </project>
              """,
            """
              <project>
                <!--~~(org.springframework.boot:spring-boot-starter-parent:2.5.0 at '')~~>--><parent>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-parent</artifactId>
                  <version>2.5.0</version>
                  <relativePath/>
                </parent>
                <artifactId>my-app</artifactId>
              </project>
              """
          )
        );
    }

    @Test
    void missingRelativePathIsMavensDefault() {
        rewriteRun(
          pomXml(
            POM.formatted("", "2.5.0", ""),
            POM.formatted("<!--~~(org.springframework.boot:spring-boot-starter-parent:2.5.0 at '../pom.xml')~~>-->", "2.5.0", "")
          )
        );
    }

    @CsvSource({
      ",'',<relativePath />",
      ",../a/pom.xml,<relativePath>../a/pom.xml</relativePath>",
      "<relativePath/>,../a/pom.xml,<relativePath>../a/pom.xml</relativePath>",
      "<relativePath>../b/pom.xml</relativePath>,'',<relativePath />",
      "<relativePath>../b/pom.xml</relativePath>,,",
      "<relativePath/>,'',<relativePath/>"
    })
    @ParameterizedTest
    void changeVersionAndRelativePath(String before, String relativePath, String after) {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new MavenParent.Matcher().groupId("org.springframework.*")
            .<ExecutionContext>asVisitor((parent, ctx) -> parent.withDeclaredVersion("2.5.1")
              .withDeclaredRelativePath(relativePath).getTree()))),
          pomXml(
            POM.formatted("", "2.5.0", before == null ? "" : "\n    " + before),
            POM.formatted("", "2.5.1", after == null ? "" : "\n    " + after)
          )
        );
    }
}
