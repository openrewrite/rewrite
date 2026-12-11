/*
 * Copyright 2023 the original author or authors.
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
import org.openrewrite.Issue;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.xml.Assertions.html;
import static org.openrewrite.xml.Assertions.jsp;
import static org.openrewrite.xml.Assertions.xml;

 class RemoveXmlTagTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {spec.recipe(new RemoveXmlTag("//bean", "**/beans.xml"));}


    @DocumentExample
    @Test
    void removeMatchingElementInMatchingFile() {
        rewriteRun(
          xml(
            """
              <beans>
                  <bean id='myBean.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """,
            """
              <beans>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """,
            documentSourceSpec -> documentSourceSpec.path("my/project/beans.xml")

          )
        );
    }

    @Test
    void elementNotMatched() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("//notBean", null)),
          xml(
            """
              <beans>
                  <bean notBean='myBean.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """
          )
        );
    }

    @Test
    void fileNotMatched() {
        rewriteRun(
          xml(
            """
              <beans>
                  <bean id='myBean.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """,
            documentSourceSpec -> documentSourceSpec.path("my/project/notBeans.xml")
          )
        );
    }

    @Test
    void fileMatcherEmpty() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("//bean", null)),
          xml(
            """
              <beans>
                  <bean id='myBean.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """,
            """
              <beans>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """,
            documentSourceSpec -> documentSourceSpec.path("my/project/notBeans.xml")
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6314")
    @Test
    void removeOnlyElementMatchingTextPredicate() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("/test/foo[text()='bar']", null)),
          xml(
            """
              <test>
                  <foo>bar</foo>
                  <foo>notBar</foo>
                  <foo/>
              </test>
              """,
            """
              <test>
                  <foo>notBar</foo>
                  <foo/>
              </test>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6314")
    @Test
    void removeOnlyElementMatchingLocalNameAndTextPredicate() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("/test/*[local-name()='foo' and text()='bar']", null)),
          xml(
            """
              <test>
                  <foo>bar</foo>
                  <foo>notBar</foo>
                  <foo/>
              </test>
              """,
            """
              <test>
                  <foo>notBar</foo>
                  <foo/>
              </test>
              """
          )
        );
    }

    @Test
    void removeEmptyParentTag() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("//project/build/pluginManagement/plugins/plugin", null)),
          xml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>sample-app</artifactId>
                  <version>1.0-SNAPSHOT</version>
                  <build>
                      <pluginManagement>
                          <plugins>
                              <plugin>
                                  <groupId>org.apache.maven.plugins</groupId>
                                  <artifactId>maven-compiler-plugin</artifactId>
                                  <version>3.8.1</version>
                              </plugin>
                          </plugins>
                      </pluginManagement>
                      <plugins>
                          <plugin>
                              <groupId>org.apache.maven.plugins</groupId>
                              <artifactId>maven-compiler-plugin</artifactId>
                              <configuration>
                                  <release>11</release>
                              </configuration>
                          </plugin>
                      </plugins>
                  </build>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>sample-app</artifactId>
                  <version>1.0-SNAPSHOT</version>
                  <build>
                      <plugins>
                          <plugin>
                              <groupId>org.apache.maven.plugins</groupId>
                              <artifactId>maven-compiler-plugin</artifactId>
                              <configuration>
                                  <release>11</release>
                              </configuration>
                          </plugin>
                      </plugins>
                  </build>
              </project>
              """
          )
        );
    }

    @Test
    void removeTheRootOfAPageMakesTheElementBeforeItTheRoot() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("/span", null)),
          html(
            """
              <div/> <!-- the div -->
              <!-- the span -->
              <span/>
              """,
            """
              <div/> <!-- the div -->
              """
          )
        );
    }

    @Test
    void removeTheFirstElementOfAPage() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("/div", null)),
          html(
            """
              <div/>
              <span/>
              """,
            """
              <span/>
              """
          )
        );
    }

    @Test
    void keepTheRootWhenTextFollowsTheElementBeforeIt() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("/span", null)),
          html(
            """
              <div/>
              text
              <span/>
              """
          )
        );
    }

    @Test
    void removeElementBeforeTheRootOfAPage() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("//jsp:useBean", null)),
          jsp(
            """
              <%@ page contentType="text/html" %>
              <jsp:useBean id="a" class="x.A"/>
              <html></html>
              """,
            """
              <%@ page contentType="text/html" %>
              <html></html>
              """
          )
        );
    }
}
