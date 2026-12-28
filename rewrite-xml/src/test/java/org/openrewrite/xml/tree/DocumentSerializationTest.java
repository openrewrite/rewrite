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
package org.openrewrite.xml.tree;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.openrewrite.internal.ObjectMappers;
import org.openrewrite.test.RewriteTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.xml.Assertions.jsp;
import static org.openrewrite.xml.Assertions.xml;

class DocumentSerializationTest implements RewriteTest {

    private static final ObjectMapper LST_MAPPER = lstMapper();

    @Test
    void xmlDocumentIsSerializedWithItsRootAsBefore() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <!-- header -->
              <project><artifactId>a</artifactId></project>
              """,
            spec -> spec.afterRecipe(doc -> {
                JsonNode json = LST_MAPPER.valueToTree(doc);
                assertThat(json.has("root")).isTrue();
                assertThat(json.has("roots")).isFalse();

                Xml.Document read = roundTrip(json);
                assertThat(read.getRoot().getName()).isEqualTo("project");
                assertThat(read.getRoots()).containsExactly(read.getRoot());
                assertThat(read.printAll()).isEqualTo(doc.printAll());
            })
          )
        );
    }

    @Test
    void pageWithSeveralTopLevelNodesIsSerializedWithItsRoots() {
        rewriteRun(
          jsp(
            """
              <%@ page contentType="text/html" %>
              <jsp:useBean id="account" class="x.Account"/>
              <html><body/></html>
              """,
            spec -> spec.afterRecipe(doc -> {
                JsonNode json = LST_MAPPER.valueToTree(doc);
                assertThat(json.has("root")).isFalse();
                assertThat(json.get("roots")).hasSize(3);

                Xml.Document read = roundTrip(json);
                assertThat(read.getRoot().getName()).isEqualTo("jsp:useBean");
                assertThat(read.getRoots()).hasSize(3);
                assertThat(read.printAll()).isEqualTo(doc.printAll());
            })
          )
        );
    }

    @Test
    void jspDirectivesInThePrologOfAnLstFromBefore8131SurviveBeingWrittenAgain() {
        rewriteRun(
          jsp(
            """
              <%@ page contentType="text/html" %>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <html><body/></html>
              """,
            spec -> spec.afterRecipe(doc -> {
                Xml.JspDirective page = (Xml.JspDirective) doc.getRoots().get(0);
                Xml.JspDirective taglib = (Xml.JspDirective) doc.getRoots().get(1);
                Xml.Prolog prolog = doc.getProlog();
                Xml.Document older = doc
                  .withProlog(new Xml.Prolog(prolog.getId(), prolog.getPrefix(), prolog.getMarkers(),
                    prolog.getXmlDecl(), List.of(), List.of(page, taglib)))
                  .withRoots(List.of(doc.getRoot()));
                assertThat(older.printAll()).isEqualTo(doc.printAll());

                Xml.Document read = roundTrip(LST_MAPPER.valueToTree(older));
                assertThat(read.printAll()).isEqualTo(doc.printAll());
            })
          )
        );
    }

    @Test
    void rootsMoveBetweenRootAndRootsAsTheyChange() {
        rewriteRun(
          jsp(
            """
              <html><body/></html>
              """,
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag html = doc.getRoot();
                assertThat(doc.getRoots()).containsExactly(html);

                Xml.Tag bean = Xml.Tag.build("<jsp:useBean id=\"account\" class=\"x.Account\"/>");
                Xml.Document withBean = doc.withRoots(List.of(bean, html.withPrefix("\n")));
                assertThat(withBean.getRoot()).isSameAs(bean);
                assertThat(withBean.getRoots()).hasSize(2);
                assertThat(LST_MAPPER.<JsonNode>valueToTree(withBean).has("root")).isFalse();

                Xml.Document back = withBean.withRoots(List.of(html));
                assertThat(back.getRoots()).containsExactly(html);
                assertThat(LST_MAPPER.<JsonNode>valueToTree(back).has("roots")).isFalse();
                assertThat(back.printAll()).isEqualTo(doc.printAll());
            })
          )
        );
    }

    private static Xml.Document roundTrip(JsonNode json) {
        try {
            return LST_MAPPER.treeToValue(json, Xml.Document.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ObjectMapper lstMapper() {
        ObjectMapper m = ObjectMappers.propertyBasedMapper(null)
          .setSerializationInclusion(JsonInclude.Include.NON_NULL);
        return m.setVisibility(m.getSerializationConfig().getDefaultVisibilityChecker()
          .withCreatorVisibility(JsonAutoDetect.Visibility.PUBLIC_ONLY)
          .withGetterVisibility(JsonAutoDetect.Visibility.NONE)
          .withIsGetterVisibility(JsonAutoDetect.Visibility.NONE)
          .withFieldVisibility(JsonAutoDetect.Visibility.ANY));
    }
}
