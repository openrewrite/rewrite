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
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.xml.Assertions.xml;

class MavenPropertyTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(toRecipe(() -> new MavenProperty.Matcher().asVisitor(property ->
          SearchResult.found(property.getTree(), property.getName() + " is " + property.getResolvedValue()))));
    }

    @DocumentExample
    @Test
    void projectAndProfileProperties() {
        rewriteRun(
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                  <a>1</a>
                  <b>${a}.2</b>
                  <c>${missing}</c>
                </properties>
                <profiles>
                  <profile>
                    <id>p</id>
                    <properties>
                      <a>3</a>
                    </properties>
                  </profile>
                </profiles>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                  <!--~~(a is 1)~~>--><a>1</a>
                  <!--~~(b is 1.2)~~>--><b>${a}.2</b>
                  <!--~~(c is ${missing})~~>--><c>${missing}</c>
                </properties>
                <profiles>
                  <profile>
                    <id>p</id>
                    <properties>
                      <!--~~(a is 3)~~>--><a>3</a>
                    </properties>
                  </profile>
                </profiles>
              </project>
              """
          )
        );
    }

    @Test
    void changeOnlyTheProjectsProperty() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new MavenProperty.Matcher().propertyName("a").matchProfiles(false)
            .<ExecutionContext>asVisitor((property, ctx) -> property.withValue("2").getTree()))),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                  <a>1</a>
                  <b>1</b>
                </properties>
                <profiles>
                  <profile>
                    <id>p</id>
                    <properties>
                      <a>1</a>
                    </properties>
                  </profile>
                </profiles>
              </project>
              """,
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <properties>
                  <a>2</a>
                  <b>1</b>
                </properties>
                <profiles>
                  <profile>
                    <id>p</id>
                    <properties>
                      <a>1</a>
                    </properties>
                  </profile>
                </profiles>
              </project>
              """
          )
        );
    }

    @Test
    void xmlThatIsNotAPom() {
        rewriteRun(
          xml("<project><properties><a>1</a></properties></project>")
        );
    }

    @ParameterizedTest
    @CsvSource({"${a},a", "${a.version},a.version"})
    void referenceToOneProperty(String value, String name) {
        assertThat(MavenProperty.propertyName(value)).isEqualTo(name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "${a}.1", "1.${a}", "${a}${b}", "$a"})
    void notAReferenceToOneProperty(String value) {
        assertThat(MavenProperty.propertyName(value)).isNull();
    }
}
