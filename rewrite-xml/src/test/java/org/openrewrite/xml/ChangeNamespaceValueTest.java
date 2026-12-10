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
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.xml.Assertions.xml;

class ChangeNamespaceValueTest implements RewriteTest {

    @DocumentExample
    @Test
    void replaceVersion24Test() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", null, "http://java.sun.com/xml/ns/j2ee", "2.4", false, null, null)),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/javaee" version="2.4"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_2_4.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="2.4"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_2_4.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void replaceVersion25Test() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", null, "http://java.sun.com/xml/ns/java", "2.5,3.0", false, null, null)),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="2.5"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://java.sun.com/xml/ns/java" version="2.5"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void replaceVersion30Test() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", null, "http://java.sun.com/xml/ns/java", "2.5,3.0", false, null, null)),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="3.0"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_3_0.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://java.sun.com/xml/ns/java" version="3.0"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_3_0.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void replaceVersion31Test() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", null, "http://xmlns.jcp.org/xml/ns/javaee", "3.1+", false, null, null)),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="3.1"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_3_1.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://xmlns.jcp.org/xml/ns/javaee" version="3.1"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_3_1.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void replaceVersion32Test() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", null, "http://xmlns.jcp.org/xml/ns/javaee", "3.1+", false, null, null)),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="3.2"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_3_2.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://xmlns.jcp.org/xml/ns/javaee" version="3.2"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_3_2.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void invalidVersionTest() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", null, "http://java.sun.com/xml/ns/j2ee", "2.5", false, null, null)),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/javaee" version="2.4"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_2_4.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void namespaceWithPrefixMatched() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue(null, "http://old.namespace", "https://new.namespace", null, true, null, null)),
          xml(
            """
              <ns0:parent
                  xmlns:ns0="http://old.namespace"
                  xmlns:xs="http://www.w3.org/2000/10/XMLSchema-instance">
                      <ns0:child>value</ns0:child>
              </ns0:parent>
              """,
            """
              <ns0:parent
                  xmlns:ns0="https://new.namespace"
                  xmlns:xs="http://www.w3.org/2000/10/XMLSchema-instance">
                      <ns0:child>value</ns0:child>
              </ns0:parent>
              """
          )
        );
    }

    @Test
    void namespaceWithoutPrefixMatched() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue(null, "http://old.namespace", "https://new.namespace", null, true, null, null)),
          xml(
            """
              <parent
                  xmlns="http://old.namespace"
                  xmlns:xs="http://www.w3.org/2000/10/XMLSchema-instance">
                      <child>value</child>
              </parent>
              """,
            """
              <parent
                  xmlns="https://new.namespace"
                  xmlns:xs="http://www.w3.org/2000/10/XMLSchema-instance">
                      <child>value</child>
              </parent>
              """
          )
        );
    }

    @Test
    void namespaceNotMatched() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue(null, "http://non.existant.namespace", "https://new.namespace", null, true, null, null)),
          xml(
            """
              <ns0:parent
                  xmlns:ns0="http://old.namespace"
                  xmlns:xs="http://www.w3.org/2000/10/XMLSchema-instance">
                      <ns0:child>value</ns0:child>
              </ns0:parent>
              """
          )
        );
    }

    @Test
    void replaceNamespaceUriAndSchemaLocation() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", "http://java.sun.com/xml/ns/j2ee", "http://java.sun.com/xml/ns/javaee", "2.4", true, "2.5", "http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd")),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="2.4"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_2_4.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://java.sun.com/xml/ns/javaee" version="2.5"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/javaee http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void replaceSchemaLocationKeepsOtherPairs() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", "http://java.sun.com/xml/ns/j2ee", "http://java.sun.com/xml/ns/javaee", "2.4", true, "2.5", "http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd")),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="2.4"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/j2ee http://java.sun.com/xml/ns/j2ee/web-app_2_4.xsd http://other.namespace http://other.namespace/other.xsd">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://java.sun.com/xml/ns/javaee" version="2.5"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xsi:schemaLocation="http://java.sun.com/xml/ns/javaee http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd http://other.namespace http://other.namespace/other.xsd">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void replaceNamespaceUriAndAddMissingSchemaLocation() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", "http://java.sun.com/xml/ns/j2ee", "http://java.sun.com/xml/ns/javaee", "2.4", true, "2.5", "http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd")),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="2.4"
                  id="WebApp_ID">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://java.sun.com/xml/ns/javaee" version="2.5"
                  id="WebApp_ID" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="http://java.sun.com/xml/ns/javaee http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void addSchemaLocationWithTheBoundSchemaInstancePrefix() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", "http://java.sun.com/xml/ns/j2ee", "http://java.sun.com/xml/ns/javaee", "2.4", true, "2.5", "http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd")),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="2.4"
                  xmlns:x="http://www.w3.org/2001/XMLSchema-instance">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://java.sun.com/xml/ns/javaee" version="2.5"
                  xmlns:x="http://www.w3.org/2001/XMLSchema-instance" x:schemaLocation="http://java.sun.com/xml/ns/javaee http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void declareSchemaInstancePrefixWhenAddingSchemaLocation() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("//web-app", "http://java.sun.com/xml/ns/j2ee", "http://java.sun.com/xml/ns/javaee", null, true, null, "http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd")),
          xml(
            """
              <root>
                  <web-app xmlns="http://java.sun.com/xml/ns/j2ee">
                  </web-app>
              </root>
              """,
            """
              <root xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="http://java.sun.com/xml/ns/javaee http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd">
                  <web-app xmlns="http://java.sun.com/xml/ns/javaee">
                  </web-app>
              </root>
              """
          ),
          xml(
            """
              <root xmlns="http://www.w3.org/2001/XMLSchema-instance" a="1" a="2">
                  <web-app xmlns="http://java.sun.com/xml/ns/j2ee">
                  </web-app>
              </root>
              """,
            """
              <root xmlns="http://www.w3.org/2001/XMLSchema-instance" a="1" a="2" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="http://java.sun.com/xml/ns/javaee http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd">
                  <web-app xmlns="http://java.sun.com/xml/ns/javaee">
                  </web-app>
              </root>
              """,
            spec -> spec.path("default-namespace.xml")
          )
        );
    }

    @Test
    void attributeNamedLikeADeclarationIsNotOne() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue(null, "http://old.namespace", "https://new.namespace", null, true, null, null)),
          xml(
            """
              <root xmlns="http://old.namespace" xmlnsLegacy="http://old.namespace"/>
              """,
            """
              <root xmlns="https://new.namespace" xmlnsLegacy="http://old.namespace"/>
              """
          )
        );
    }

    @Test
    void rebindMisspelledSchemaInstanceNamespace() {
        rewriteRun(
          spec -> spec.recipe(new ChangeNamespaceValue("web-app", "http://java.sun.com/xml/ns/j2ee", "http://java.sun.com/xml/ns/javaee", "2.4", true, "2.5", "http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd")),
          xml(
            """
              <web-app xmlns="http://java.sun.com/xml/ns/j2ee" version="2.4"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-Instance">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """,
            """
              <web-app xmlns="http://java.sun.com/xml/ns/javaee" version="2.5"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="http://java.sun.com/xml/ns/javaee http://java.sun.com/xml/ns/javaee/web-app_2_5.xsd">
                  <display-name>testWebDDNamespace</display-name>
              </web-app>
              """
          )
        );
    }

    @Test
    void instanceName() {
        assertThat(new ChangeNamespaceValue(
          "web-app", null, "http://java.sun.com/xml/ns/j2ee", "2.4", false, null, null).getInstanceName())
          .isEqualTo("Change XML attribute of a specific resource version `web-app` to `http://java.sun.com/xml/ns/j2ee`");
    }
}
