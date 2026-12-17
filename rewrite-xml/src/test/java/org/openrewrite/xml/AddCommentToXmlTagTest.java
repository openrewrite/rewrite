/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.xml;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.xml.Assertions.xml;


class AddCommentToXmlTagTest implements RewriteTest {

    @DocumentExample
    @Test
    void addCommentToDependencyBlock() {
        rewriteRun(
          spec -> spec.recipe(
            new AddCommentToXmlTag(
              "/project/dependencies",
              " Comment text "
            )
          ),
          xml(
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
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
                    <groupId>junit</groupId>
                    <artifactId>junit</artifactId>
                    <version>4.13.1</version>
                    <scope>test</scope>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <!-- Comment text -->
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>29.0-jre</version>
                  </dependency>
                  <dependency>
                    <groupId>junit</groupId>
                    <artifactId>junit</artifactId>
                    <version>4.13.1</version>
                    <scope>test</scope>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void addCommentBeforeSelfClosingTag() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToXmlTag("//foo", " hello ")),
          xml(
            "<root><foo bar=\"baz\"/></root>",
            "<root><!-- hello --><foo bar=\"baz\"/></root>"
          )
        );
    }

    @Test
    void addCommentBeforeSelfClosingTagPreservesIndentation() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToXmlTag("//foo", " hello ")),
          xml(
            """
              <root>
                  <foo bar="baz"/>
              </root>
              """,
            """
              <root>
                  <!-- hello -->
                  <foo bar="baz"/>
              </root>
              """
          )
        );
    }

    @Test
    void addCommentToEmptyTag() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToXmlTag("//foo", " hello ")),
          xml(
            "<root><foo></foo></root>",
            "<root><foo><!-- hello --></foo></root>"
          )
        );
    }

    @Test
    void doesNotDuplicateCommentBeforeSelfClosingTag() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToXmlTag("//foo", " hello ")),
          xml(
            "<root><!-- hello --><foo bar=\"baz\"/></root>"
          )
        );
    }

    @Test
    void doesNotDuplicateCommentInsideTag() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToXmlTag("//foo", " hello ")),
          xml(
            "<root><foo bar=\"baz\"><!-- hello --></foo></root>"
          )
        );
    }

    @Test
    void instanceName() {
        assertThat(new AddCommentToXmlTag("//foo", " hello ").getInstanceName())
          .isEqualTo("Add a comment to an XML tag matching `//foo`");
    }
}
