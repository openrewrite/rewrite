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
package org.openrewrite.xml.trait;

import org.junit.jupiter.api.Test;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.trait.Reference;
import org.openrewrite.xml.tree.Xml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.openrewrite.xml.Assertions.jsp;
import static org.openrewrite.xml.Assertions.xml;

class JspReferenceTest implements RewriteTest {

    @Test
    void pageImports() {
        rewriteRun(jsp(
          """
            <%@ page contentType="text/html" import="java.util.List, javax.servlet.http.*,
                javax.servlet.jsp.PageContext,com.acme.Outer$Inner" %>
            <%@ page import="com.acme.model.Owner" %>
            <html></html>
            """,
          spec -> spec.beforeRecipe(doc -> assertThat(doc.getReferences().getReferences())
            .extracting(Reference::getKind, Reference::getValue)
            .containsExactlyInAnyOrder(
              tuple(Reference.Kind.TYPE, "java.util.List"),
              tuple(Reference.Kind.PACKAGE, "javax.servlet.http"),
              tuple(Reference.Kind.TYPE, "javax.servlet.jsp.PageContext"),
              tuple(Reference.Kind.TYPE, "com.acme.Outer$Inner"),
              tuple(Reference.Kind.TYPE, "com.acme.model.Owner")))
        ));
    }

    @Test
    void namesInOneAttributeShareItsTree() {
        rewriteRun(jsp(
          """
            <%@ page import="java.util.List, java.util.Map" %>
            <html></html>
            """,
          spec -> spec.beforeRecipe(doc -> assertThat(doc.getReferences().getReferences())
            .extracting(Reference::getTree)
            .hasSize(2)
            .allSatisfy(tree -> assertThat(tree).isInstanceOfSatisfying(Xml.Attribute.class,
              attribute -> assertThat(attribute.getKeyAsString()).isEqualTo("import"))))
        ));
    }

    @Test
    void useBean() {
        rewriteRun(jsp(
          """
            <html>
              <jsp:useBean id="cart" class="com.acme.Cart" type="javax.servlet.http.HttpSessionBindingListener" scope="session"/>
              <jsp:useBean id="owner" beanName="com.acme.model.Owner" type="java.lang.Object"/>
              <div class="com.acme.NotAType"><input type="com.acme.NotAType"/></div>
            </html>
            """,
          spec -> spec.beforeRecipe(doc -> assertThat(doc.getReferences().getReferences())
            .extracting(Reference::getValue)
            .containsExactlyInAnyOrder("com.acme.Cart", "javax.servlet.http.HttpSessionBindingListener",
              "com.acme.model.Owner", "java.lang.Object"))
        ));
    }

    @Test
    void tagFileDirectives() {
        rewriteRun(xml(
          """
            <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="2.0">
              <jsp:directive.tag body-content="empty" import="com.acme.model.*"/>
              <jsp:directive.attribute name="owner" required="true" type="com.acme.model.Owner"/>
              <jsp:directive.attribute name="label" deferredValueType="java.lang.String"/>
              <jsp:directive.attribute name="action" deferredMethodSignature="void act(com.acme.Event)"/>
              <jsp:directive.variable name-given="current" variable-class="com.acme.model.Pet"/>
              <span>${owner.lastName}</span>
            </jsp:root>
            """,
          spec -> spec.path("WEB-INF/tags/owner.tagx").beforeRecipe(doc -> assertThat(doc.getReferences().getReferences())
            .extracting(Reference::getKind, Reference::getValue)
            .containsExactlyInAnyOrder(
              tuple(Reference.Kind.PACKAGE, "com.acme.model"),
              tuple(Reference.Kind.TYPE, "com.acme.model.Owner"),
              tuple(Reference.Kind.TYPE, "java.lang.String"),
              tuple(Reference.Kind.TYPE, "com.acme.Event"),
              tuple(Reference.Kind.TYPE, "com.acme.model.Pet")))
        ));
    }

    @Test
    void jspSyntaxTagFileDirectives() {
        rewriteRun(jsp(
          """
            <%@ tag body-content="scriptless" import="com.acme.model.*" %>
            <%@ attribute name="owner" required="true" type="com.acme.model.Owner" %>
            <%@ variable name-given="current" variable-class="com.acme.model.Pet" %>
            <span>${owner.lastName}</span>
            <jsp:doBody/>
            """,
          spec -> spec.path("WEB-INF/tags/owner.tag").beforeRecipe(doc -> assertThat(doc.getReferences().getReferences())
            .extracting(Reference::getKind, Reference::getValue)
            .containsExactlyInAnyOrder(
              tuple(Reference.Kind.PACKAGE, "com.acme.model"),
              tuple(Reference.Kind.TYPE, "com.acme.model.Owner"),
              tuple(Reference.Kind.TYPE, "com.acme.model.Pet")))
        ));
    }

    @Test
    void jspDocumentDirectives() {
        rewriteRun(xml(
          """
            <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="2.0">
              <jsp:directive.page import="javax.servlet.http.HttpServletRequest, java.util.*"/>
              <jsp:directive.attribute name="pets" type="java.util.List&lt;com.acme.model.Pet&gt;"/>
              <p>hi</p>
            </jsp:root>
            """,
          spec -> spec.path("WEB-INF/tags/pets.tagx").beforeRecipe(doc -> assertThat(doc.getReferences().getReferences())
            .extracting(Reference::getKind, Reference::getValue)
            .containsExactlyInAnyOrder(
              tuple(Reference.Kind.TYPE, "javax.servlet.http.HttpServletRequest"),
              tuple(Reference.Kind.PACKAGE, "java.util"),
              tuple(Reference.Kind.TYPE, "java.util.List"),
              tuple(Reference.Kind.TYPE, "com.acme.model.Pet")))
        ));
    }

    @Test
    void tagLibraryDescriptor() {
        rewriteRun(xml(
          """
            <taglib xmlns="http://java.sun.com/xml/ns/javaee" version="2.1">
              <tlib-version>1.0</tlib-version>
              <short-name>acme</short-name>
              <uri>http://acme.com/tags</uri>
              <validator><validator-class>com.acme.web.TagValidator</validator-class></validator>
              <listener><listener-class>com.acme.web.TagListener</listener-class></listener>
              <tag>
                <name>price</name>
                <tag-class>com.acme.web.tags.PriceTag</tag-class>
                <tei-class>com.acme.web.tags.PriceTei</tei-class>
                <body-content>empty</body-content>
                <variable><name-given>total</name-given><variable-class>java.math.BigDecimal</variable-class></variable>
                <attribute><name>value</name><type>com.acme.web.Money</type></attribute>
                <attribute><name>onChange</name><deferred-method><method-signature>void changed(com.acme.web.Money)</method-signature></deferred-method></attribute>
              </tag>
              <function>
                <name>format</name>
                <function-class>com.acme.web.Functions</function-class>
                <function-signature>java.lang.String format(com.acme.web.Money, java.util.Locale)</function-signature>
              </function>
            </taglib>
            """,
          spec -> spec.path("WEB-INF/acme.tld").beforeRecipe(doc -> assertThat(doc.getReferences().getReferences())
            .extracting(Reference::getValue)
            .containsExactlyInAnyOrder("com.acme.web.TagValidator", "com.acme.web.TagListener",
              "com.acme.web.tags.PriceTag", "com.acme.web.tags.PriceTei", "java.math.BigDecimal",
              "com.acme.web.Money", "com.acme.web.Money", "com.acme.web.Functions", "java.lang.String",
              "com.acme.web.Money", "java.util.Locale"))
        ));
    }

    @Test
    void jsp11TagLibraryDescriptor() {
        rewriteRun(xml(
          """
            <taglib>
              <tlibversion>1.0</tlibversion>
              <shortname>acme</shortname>
              <tag>
                <name>price</name>
                <tagclass>com.acme.web.tags.PriceTag</tagclass>
                <teiclass>com.acme.web.tags.PriceTei</teiclass>
              </tag>
            </taglib>
            """,
          spec -> spec.path("WEB-INF/acme.tld").beforeRecipe(doc -> assertThat(doc.getReferences().getReferences())
            .extracting(Reference::getValue)
            .containsExactlyInAnyOrder("com.acme.web.tags.PriceTag", "com.acme.web.tags.PriceTei"))
        ));
    }

    @Test
    void notInOtherHtmlOrXml() {
        rewriteRun(
          xml(
            """
              <html><jsp:useBean id="cart" class="com.acme.Cart"/></html>
              """,
            spec -> spec.path("index.html").beforeRecipe(doc ->
              assertThat(doc.getReferences().getReferences()).isEmpty())
          ),
          xml(
            """
              <tag><tag-class>com.acme.web.tags.PriceTag</tag-class></tag>
              """,
            spec -> spec.path("config.xml").beforeRecipe(doc ->
              assertThat(doc.getReferences().getReferences()).isEmpty())
          )
        );
    }
}
