/*
 * Copyright 2020 the original author or authors.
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

import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.atn.ATNConfigSet;
import org.antlr.v4.runtime.dfa.DFA;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.Parser.Input;
import org.openrewrite.SourceFile;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.trait.Reference;
import org.openrewrite.tree.ParseError;
import org.openrewrite.xml.internal.grammar.XMLLexer;
import org.openrewrite.xml.internal.grammar.XMLParser;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.xml.Assertions.xml;

@SuppressWarnings({"CheckDtdRefs", "CheckTagEmptyBody"})
class XmlParserTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(toRecipe(
          () -> new XmlVisitor<>() {
              @Override
              public Xml visitDocTypeDecl(Xml.DocTypeDecl docTypeDecl, ExecutionContext executionContext) {
                  assertNotNull(docTypeDecl.getPrefixUnsafe(), "prefix should not be null");
                  assertNotNull(docTypeDecl.getName(), "name should not be null");
                  assertNotNull(docTypeDecl.getInternalSubset(), "internalSubset should not be null");
                  assertNotNull(docTypeDecl.getBeforeTagDelimiterPrefix(), "beforeTagDelimiterPrefix should not be null");
                  return super.visitDocTypeDecl(docTypeDecl, executionContext);
              }
          }
        ));
    }

    @Test
    void internalDTDWithExternalPublicIdentifierEntity() {
        rewriteRun(
          //language=xml
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <!DOCTYPE book [
                <!ENTITY % extDTD PUBLIC "-//Example//DTD Extra//EN" "extra.dtd">
              ]>
              <book></book>
              """
          )
        );
    }

    @Test
    void internalDTDWithMultipleEntities() {
        rewriteRun(
          //language=xml
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <!DOCTYPE book [
                <!ENTITY % extDTD PUBLIC "-//Example//DTD Extra//EN" "extra.dtd">
                <!ENTITY % other PUBLIC "-//Example//DTD Other//EN" "other.dtd">
                <!ELEMENT p ANY>
              ]>
              <book></book>
              """
          )
        );
    }

    @Test
    void websphereTableMapping() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <RDBSchema:RDBTable xmi:version="2.0" xmlns:xmi="http://www.omg.org/XMI" xmlns:RDBSchema="RDBSchema.xmi" xmi:id="RDBTable_1" name="XBONUS">
                <database href="META-INF/Schema/SAMPLE.dbxmi#RDBDatabase_1"/>
                <schema href="META-INF/Schema/SAMPLE_APP.schxmi#RDBSchema_1"/>
                <columns xmi:type="RDBSchema:RDBColumn" xmi:id="RDBColumn_1" name="ADDR_ID" allowNull="false">
                  <type xmi:type="RDBSchema:SQLCharacterStringType" xmi:id="SQLCharacterStringType_1" length="250"/>
                </columns>
              </RDBSchema:RDBTable>
              """,
            spec -> spec.path("ejbModule/META-INF/Schema/XBONUS.tblxmi")
          )
        );
    }

    @Test
    void jsp() {
        rewriteRun(
          xml(
            //language=html
            """
              <!DOCTYPE html>
              <%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %>
              <%@ taglib prefix="s" uri="/struts-tags" %>
              <html lang="en">
                <head>
                  <meta http-equiv="Content-Type" content="text/html; charset=UTF-8"/>
                  <title>Hello World!</title>
                </head>
                <body>
                  <h2><s:property value="messageStore.message" /></h2>
                </body>
              </html>
              """,
            spec -> spec.path("index.jsp")
          )
        );
    }

    @Test
    void jspScriptlet() {
        rewriteRun(
          xml(
            //language=html
            """
              <!DOCTYPE html>
              <html>
                <body>
                  <%
                    String name = request.getParameter("name");
                    if (name == null) {
                        name = "Guest";
                    }
                  %>
                  <h1>Welcome!</h1>
                </body>
              </html>
              """,
            spec -> spec.path("scriptlet.jsp")
          )
        );
    }

    @Test
    void jspExpression() {
        rewriteRun(
          xml(
            //language=html
            """
              <!DOCTYPE html>
              <html>
                <body>
                  <h1>Current time: <%= new java.util.Date() %></h1>
                  <p>Your name: <%= request.getParameter("name") %></p>
                </body>
              </html>
              """,
            spec -> spec.path("expression.jsp")
          )
        );
    }

    @Test
    void jspDeclaration() {
        rewriteRun(
          xml(
            //language=html
            """
              <!DOCTYPE html>
              <%!
                private int counter = 0;

                public int incrementCounter() {
                    return ++counter;
                }
              %>
              <html>
                <body>
                  <h1>Page visits: <%= incrementCounter() %></h1>
                </body>
              </html>
              """,
            spec -> spec.path("declaration.jsp")
          )
        );
    }

    @Test
    void jspComment() {
        rewriteRun(
          xml(
            //language=html
            """
              <!DOCTYPE html>
              <html>
                <body>
                  <%-- This is a JSP comment that won't appear in the HTML output --%>
                  <h1>Hello World</h1>
                  <%--
                    Multi-line JSP comment
                    for documenting JSP code
                  --%>
                </body>
              </html>
              """,
            spec -> spec.path("comment.jsp")
          )
        );
    }

    @Test
    void jspEmptyFile() {
        rewriteRun(
          xml(
            //language=html
            """
              """,
            spec -> spec.path("empty.jsp")
          )
        );
    }

    @Test
    void jspNoHtmlContent() {
        rewriteRun(
          xml(
            //language=html
            """
              <%-- This is a JSP comment that won't appear in the HTML output --%>
              """,
            spec -> spec.path("noHtmlContent.jsp")
          )
        );
    }

    @Test
    void jspScriptletBeforeHtml() {
        rewriteRun(
          xml(
            //language=html
            """
              <%-- This is a JSP comment that won't appear in the HTML output --%>
              <% String test = "hello"; %>
              <html></html>
              """,
            spec -> spec.path("scripletBeforeHtml.jsp")
          )
        );
    }

    @Test
    void mixedJspElements() {
        rewriteRun(
          xml(
            //language=html
            """
              <!DOCTYPE html>
              <%@ page language="java" contentType="text/html; charset=UTF-8" %>
              <html>
                <body>
                  <%!
                    private String greeting = "Hello";
                  %>
                  <%-- Display greeting --%>
                  <h1><%= greeting %> from JSP!</h1>
                  <%
                    for(int i = 1; i <= 3; i++) {
                  %>
                    <p>Line <%= i %></p>
                  <% } %>
                </body>
              </html>
              """,
            spec -> spec.path("mixed.jsp")
          )
        );
    }

    @Test
    void lowerCaseDocType() {
        rewriteRun(
          xml(
            //language=html
            """
              <!doctype html>
              <html lang="en">
                <body>
                  <h2><s:property value="messageStore.message" /></h2>
                </body>
              </html>
              """
          )
        );
    }

    @Test
    void htmlVoidElementInJsp() {
        rewriteRun(
          xml(
            //language=html
            """
              <html lang="en">
              <body>
              	<br>
              	Message
              	<br>
              </body>
              </html>
              """,
            spec -> spec.path("voids.jsp")
          )
        );
    }

    @Test
    void htmlVoidElementsWithAttributesInJsp() {
        rewriteRun(
          xml(
            //language=html
            """
              <html>
              <head>
                <meta charset="utf-8">
                <link rel="stylesheet" href="app.css">
              </head>
              <body>
                <img src="logo.png" alt="logo">
                <input type="text" name="q">
                <hr>
              </body>
              </html>
              """,
            spec -> spec.path("attrs.jsp")
          )
        );
    }

    @Test
    void springBootWelcomeJsp() {
        rewriteRun(
          xml(
            //language=html
            """
              <!DOCTYPE html>

              <%@ taglib prefix="spring" uri="http://www.springframework.org/tags"%>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core"%>

              <html lang="en">

              <body>
              	<c:url value="/resources/text.txt" var="url"/>
              	<spring:url value="/resources/text.txt" htmlEscape="true" var="springUrl" />
              	Spring URL: ${springUrl} at ${time}
              	<br>
              	JSTL URL: ${url}
              	<br>
              	Message: ${message}
              </body>

              </html>
              """,
            spec -> spec.path("welcome.jsp")
          )
        );
    }

    @Test
    void voidElementNameAsContainerStillParsesInXml() {
        // In real XML (htmlMode off), an element that happens to share a name with an HTML
        // void element but has content and a matching close tag must still parse normally.
        rewriteRun(
          xml(
            """
              <root>
                <link>https://example.com</link>
                <source>generated</source>
              </root>
              """
          )
        );
    }

    @Test
    void voidElementsNeedNoFullContextPrediction() {
        XMLParser parser = new XMLParser(new CommonTokenStream(new XMLLexer(CharStreams.fromString(
          "<html><body><p>a<br>b</p><img src=\"logo.png\"><input name=\"q\"></body></html>"))));
        parser.htmlMode = true;
        AtomicInteger fullContextPredictions = new AtomicInteger();
        AtomicInteger syntaxErrors = new AtomicInteger();
        parser.addErrorListener(new BaseErrorListener() {
            @Override
            public void reportAttemptingFullContext(Parser recognizer, DFA dfa, int startIndex, int stopIndex,
                                                    BitSet conflictingAlts, ATNConfigSet configs) {
                fullContextPredictions.incrementAndGet();
            }

            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line,
                                    int charPositionInLine, String msg, RecognitionException e) {
                syntaxErrors.incrementAndGet();
            }
        });
        parser.document();
        assertThat(fullContextPredictions.get()).isZero();
        assertThat(syntaxErrors.get()).isZero();
    }

    @Test
    void voidElementKeepsItsOwnEndTag() {
        rewriteRun(
          xml(
            "<div><br></br></div>",
            spec -> spec.path("page.jsp").afterRecipe(doc ->
              assertThat(((Xml.Tag) doc.getRoot().getContent().get(0)).getClosing()).isNotNull())
          )
        );
    }

    @Test
    void voidElementLeniencyIsHtmlOnly() {
        // In a plain .xml file (htmlMode off) an unclosed <br> remains malformed XML and is
        // preserved verbatim as a ParseError, rather than being treated as an HTML void element.
        SourceFile parsed = XmlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
          }), "<root>\n<br>\n</root>")
          .findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(ParseError.class);
        assertThat(parsed.printAll()).isEqualTo("<root>\n<br>\n</root>");
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "<t k=\"\" abc \"v\"/>",
      "<t k=\"\" a b \"v\"/>",
      "<t k=\"\" x = 1 \"v\"/>",
      "<t k=\"\" 10.0.0.1 \"v\"/>",
      "<t k=\"\" \"orphan\"/>",
      "<?xml version=\"1.0\" \"orphan\"?><t/>",
      "<t k=\"\"\fabc=\"v\"/>",
    })
    void malformedAttributeIsNotSilentlyAccepted(@Language("xml") String source) {
        SourceFile parsed = XmlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
          }), source)
          .findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(ParseError.class);
        assertThat(parsed.printAll()).isEqualTo(source);
        assertThat(parsed.getMarkers().findFirst(ParseExceptionResult.class).orElseThrow().getMessage())
          .contains("Malformed attribute");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "<root><a></b></root> | Mismatched closing tag </b>",
      "<table><tr><td><label><details><summary>Request</summary></label></td></tr></table> | Mismatched closing tag </label>",
      "<Root></root> | Mismatched closing tag </root>",
      "<root><a> | Unclosed element <a>",
      "<root><a></a> | Unclosed element <root>",
    })
    void unbalancedTagsAreNotSilentlyAccepted(String source, String expectedMessage) {
        SourceFile parsed = XmlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
          }), source)
          .findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(ParseError.class);
        assertThat(parsed.printAll()).isEqualTo(source);
        assertThat(parsed.getMarkers().findFirst(ParseExceptionResult.class).orElseThrow().getMessage())
          .contains(expectedMessage);
    }

    @Test
    void mismatchedClosingTagNamesBothPositions() {
        SourceFile parsed = XmlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
          }), "<table>\n  <tr><td><label>\n    <details><summary>Request</summary>\n  </label></td></tr>\n</table>")
          .findFirst().orElseThrow();
        assertThat(parsed.getMarkers().findFirst(ParseExceptionResult.class).orElseThrow().getMessage())
          .contains("Mismatched closing tag </label> at line 4, column 3 for <details> opened at line 3, column 5");
    }

    @Test
    void malformedAttributeIsReportedOverTheUnbalancedTagsItCauses() {
        SourceFile parsed = XmlParser.builder().build()
          .parseInputs(List.of(Input.fromString(Path.of("head.html"), """
            <head>
            <link rel="icon" href="favicon.png">
            <link rel="alternate" title="{{ partial "docs/title" . }}">
            </head>
            """)), null, new InMemoryExecutionContext(t -> {
          }))
          .findFirst().orElseThrow();
        assertThat(parsed.getMarkers().findFirst(ParseExceptionResult.class).orElseThrow().getMessage())
          .contains("Malformed attribute in head.html at line 3");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "misnested.html | <div><b><i>x</b></i></div>",
      "conditional.jsp | <div><% if (x) { %><a href=\"/x\"><% } else { %><span><% } %>text<% if (x) { %></a><% } else { %></span><% } %></div>",
    })
    void htmlToleratesMismatchedClosingTagsThatStillBalance(String path, String source) {
        rewriteRun(
          xml(source, spec -> spec.path(path))
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "<jsp:root><Div></div></jsp:root> | Mismatched closing tag </div>",
      "<jsp:root><b><i>x</b></i></jsp:root> | Mismatched closing tag </b>",
      "<jsp:root><br></jsp:root> | Mismatched closing tag </jsp:root>",
    })
    void jspxIsParsedAsStrictXml(String source, String expectedMessage) {
        SourceFile parsed = XmlParser.builder().build()
          .parseInputs(List.of(Input.fromString(Path.of("page.jspx"), source)), null,
            new InMemoryExecutionContext(t -> {
            }))
          .findFirst().orElseThrow();
        assertThat(parsed.getMarkers().findFirst(ParseExceptionResult.class).orElseThrow().getMessage())
          .contains(expectedMessage);
    }

    @Test
    void htmlReportsTheMismatchBehindAnUnclosedElement() {
        SourceFile parsed = XmlParser.builder().build()
          .parseInputs(List.of(Input.fromString(Path.of("rest.html"),
            "<table><tr><td><label><details><summary>Request</summary></label></td></tr></table>")),
            null, new InMemoryExecutionContext(t -> {
          }))
          .findFirst().orElseThrow();
        assertThat(parsed.getMarkers().findFirst(ParseExceptionResult.class).orElseThrow().getMessage())
          .contains("Mismatched closing tag </label>");
    }

    @Test
    void htmlClosingTagsMatchIgnoringCase() {
        rewriteRun(
          xml(
            "<TABLE><TR><TD>cell</td></tr></table>",
            spec -> spec.path("legacy.jsp")
          )
        );
    }

    @Test
    void attributeValueWithUnescapedQuotes() {
        SourceFile parsed = XmlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
          }), """
            <policies>
                <inbound>
                    <set-variable name="allowedIps" value="@{
                        string ips = "";
                        ips += "10.0.0.1,";
                        return ips;
                    }" />
                </inbound>
            </policies>
            """)
          .findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(ParseError.class);
        assertThat(parsed.getMarkers().findFirst(ParseExceptionResult.class).orElseThrow().getMessage())
          .contains("Malformed attribute");
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "<set-variable value='@{ string ips = \"\"; ips += \"10.0.0.1,\"; return ips; }'/>",
      "<set-variable value=\"@{ string ips = &quot;10.0.0.1&quot;; return ips; }\"/>",
    })
    void wellFormedEmbeddedExpressionsKeepTheirFullValue(@Language("xml") String source) {
        SourceFile parsed = XmlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
          }), source)
          .findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(Xml.Document.class);
        assertThat(((Xml.Document) parsed).getRoot().getAttributes().get(0).getValueAsString())
          .contains("10.0.0.1")
          .endsWith("}");
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2189")
    @Test
    void specialCharacters() {
        rewriteRun(
          xml("<project>Some &#39;Example&#39;</project>")
        );
    }

    @Test
    void parseXmlDocument() {
        rewriteRun(
          xml(
            """
              <?xml
                  version="1.0" encoding="UTF-8"?>
              <?xml-stylesheet href="mystyle.css" type="text/css"?>
              <!DOCTYPE beans PUBLIC "-//SPRING//DTD BEAN 2.0//EN"
                  "http://www.springframework.org/dtd/spring-beans-2.0.dtd">
              <beans >
                  <bean id="myBean"/>
              </beans>
              """
          )
        );
    }

    @Test
    void javaReferenceDocument() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <beans xmlns="http://www.springframework.org/schema/beans"
                  xsi:schemaLocation="http://www.springframework.org/schema/beans http://www.springframework.org/schema/beans/spring-beans.xsd">
                <bean id="testBean" class="org.springframework.beans.TestBean" scope="prototype">
                  <property name="age" value="10"/>
                  <property name="sibling">
                      <bean class="org.springframework.beans.TestBean">
                          <property name="age" value="11" class="java.lang.Integer"/>
                          <property name="someName">
                              <value>java.lang.String</value>
                          </property>
                          <property name="someOtherName">
                              <value>java.lang</value>
                          </property>
                      </bean>
                  </property>
                </bean>
              </beans>
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getReferences().getReferences().stream().anyMatch(typeRef -> "java.lang.String".equals(typeRef.getValue()))).isTrue();
                assertThat(doc.getReferences().getReferences().stream().anyMatch(typeRef -> typeRef.getKind() == Reference.Kind.TYPE)).isTrue();
                assertThat(doc.getReferences().getReferences().stream().anyMatch(typeRef -> typeRef.getKind() == Reference.Kind.PACKAGE)).isTrue();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2290")
    @Test
    void cdataTagWhitespace() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <suppressions xmlns="https://jeremylong.github.io/DependencyCheck/dependency-suppression.1.3.xsd">
                  <suppress>
                      <notes>
                          <![CDATA[
                        file name: foo.jar
                        ]]>
                      </notes>
                      <gav regex="true">^:foo:.*${'$'}</gav>
                      <cve>CVE-2020-000</cve>
                  </suppress>
              </suppressions>
              """
          )
        );
    }

    @Test
    void parsePomDocument() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <!-- comment -->
              <project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd">
                <modelVersion>4.0.0</modelVersion>
                <parent>
                  <groupId>com.google.guava</groupId>
                  <artifactId>guava-parent</artifactId>
                  <version>28.2-jre</version>
                </parent>
                <artifactId>guava</artifactId>
                <packaging>bundle</packaging>
                <name>Guava: Google Core Libraries for Java</name>
              </project>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/145")
    @Test
    void commentBeforeContent() {
        rewriteRun(
          xml(
            """
              <foo>
                  <a><!-- comment -->a</a>
              </foo>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3301")
    @Test
    void singleQuestionMarkContent() {
        rewriteRun(
          xml(
            """
              <foo>
                  <a><!-- comment -->a</a>
                  <literal>List&lt;?&gt;</literal>
              </foo>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/145")
    @Test
    void commentBeforeContentNewline() {
        rewriteRun(
          xml(
            """
              <foo>
                  <a>
                      <!-- comment -->
                      a
                  </a>
              </foo>
              """
          )
        );
    }


    @Issue("https://github.com/openrewrite/rewrite/issues/145")
    @Test
    void commentAfterContent() {
        rewriteRun(
          xml(
            """
              <foo>
                  <a>a<!-- comment --></a>
              </foo>
              """
          )
        );
    }


    @Issue("https://github.com/openrewrite/rewrite/issues/145")
    @Test
    void commentAfterContentNewline() {
        rewriteRun(
          xml(
            """
              <foo>
                  <a>
                      a
                      <!-- comment -->
                  </a>
              </foo>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1150")
    @Test
    void parseDocTypeWithoutExternalId() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <!DOCTYPE configuration >

              <configuration scan="true">
                  <root>
                      <level>WARN</level>
                      <appender-ref ref="CONSOLE"/>
                  </root>
              </configuration>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1203")
    @Test
    void dtdSubsetMarkupDecl() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0"?>
              <!DOCTYPE p [
                  <!ELEMENT p ANY>
              ]>
              <p>Hello world!</p>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1203")
    @Test
    void dtdSubsetParamEntityRef() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0"?>
              <!DOCTYPE p [
                  %entity;
              ]>
              <p>Hello world!</p>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1203")
    @Test
    void dtdSubsetComment() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0"?>
              <!DOCTYPE p [
                  <!-- comment -->
              ]>
              <p>Hello world!</p>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2567")
    @Test
    void dtdEntityWithAngleBracketsInQuotedValue() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <!DOCTYPE rules [
              <!ENTITY ambiguous_date '
                      <token regexp="yes">0?[1-9]|1[0-2]</token>
                      <token>/</token>
                      <token regexp="yes">0?[1-9]|1[0-2]</token>
                      <token>/</token>
                      <token regexp="yes">\\d\\d\\d\\d</token>
                  '>
              ]>
              <rules>
                  <rule>&ambiguous_date;</rule>
              </rules>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1243")
    @Test
    void processingInstructions() {
        rewriteRun(
          xml(
            """
              <?xml-stylesheet href="mystyle.css" type="text/css"?>
              <execution>
                  <?m2e execute onConfiguration,onIncremental?>
              </execution>
              """
          )
        );
    }

    /**
     * The XML specification makes a processing instruction's data optional:
     * {@code PI ::= '<?' PITarget (S (Char* - (Char* '?>' Char*)))? '?>'}.
     */
    @Test
    void processingInstructionWithoutData() {
        rewriteRun(
          xml(
            """
              <?xml-stylesheet?>
              <execution>
                  <?m2e?>
              </execution>
              """
          )
        );
    }

    @Test
    void processingInstructionWithOnlyWhitespaceAfterTarget() {
        rewriteRun(
          xml(
            """
              <execution>
                  <?m2e ?>
              </execution>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1382")
    @Test
    void utf8BOMCharacters() {
        rewriteRun(
          xml(
            "ï»¿<?xml version=\"1.0\" encoding=\"UTF-8\"?><test></test>"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1382")
    @MethodSource
    @ParameterizedTest
    void utf8WithAndWithoutBom(@Language("xml") String xml, boolean hasBom) {
        XmlParser parser = XmlParser.builder().build();
        SourceFile parsed = parser.parse(xml).findFirst().orElseThrow();

        assertThat(parsed).isInstanceOf(Xml.class);

        assertThat(parsed.isCharsetBomMarked()).isEqualTo(hasBom);

        SourceFile checked = parser.requirePrintEqualsInput(
          parsed, Input.fromString(xml), null, new InMemoryExecutionContext()
        );

        assertThat(checked).isNotInstanceOf(ParseError.class);
        assertThat(checked).isSameAs(parsed);

        rewriteRun(xml(xml));
    }

    static Stream<Arguments> utf8WithAndWithoutBom() {
        return Stream.of(
            Arguments.of("""
              <?xml version="1.0" encoding="UTF-8"?><a />
              """, false),
            Arguments.of("""
              \uFEFF<?xml version="1.0" encoding="UTF-8"?><a />
              """, true),
            Arguments.of("""
              <?xml version="1.0" encoding="UTF-8"?><test></test>
              """, false),
            Arguments.of("""
              \uFEFF<?xml version="1.0" encoding="UTF-8"?><test></test>
              """, true)
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2250")
    @Test
    void preserveSpaceBeforeAttributeAssignment() {
        rewriteRun(
          xml(
            """
              <?xml version = "1.0" encoding    =   "UTF-8" standalone = "no" ?><blah></blah>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3175")
    @Test
    void linkWithQuestionMark() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="ISO-8859-1"?>
              <?xml-stylesheet type="text/xsl" href="/name/other?link"?>
              <blah></blah>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3442")
    @Test
    void preserveWhitespaceOnEntities() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <message><text>&lt;?xml version='1.0' encoding='UTF-8'?&gt;&#13;
              &lt;note&gt;&#13;
                  &lt;to&gt;Tove&lt;/to&gt;&#13;
                  &lt;from&gt;Jani&lt;/from&gt;&#13;
                  &lt;heading&gt;Reminder&lt;/heading&gt;&#13;
                  &lt;body&gt;Don't forget me this weekend!&lt;/body&gt;&#13;
              &lt;/note&gt;&#13;
              &#13;
              </text></message>
              """
          )
        );
    }

    @Test
    void jspxDocument() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" xmlns:c="http://java.sun.com/jsp/jstl/core" version="2.0">
                <jsp:directive.page contentType="text/html; charset=UTF-8"/>
                <c:forEach var="item" items="${items}">
                  <p>${item.name}</p>
                </c:forEach>
                <jsp:text><![CDATA[<br>]]></jsp:text>
              </jsp:root>
              """,
            spec -> spec.path("WEB-INF/views/items.jspx")
          )
        );
    }

    @DisabledOnOs(OS.WINDOWS)
    @ParameterizedTest
    @ValueSource(strings = {
      "foo.xml",
      "foo.XML",
      "proj.csproj",
      "proj.Csproj",
      "/foo/bar/baz.jsp",
      "/foo/bar/baz.jspx",
      "WEB-INF/tags/greeting.tagx",
      "ejbModule/META-INF/Map.mapxmi",
      "ejbModule/META-INF/Schema/CUSTOMER.tblxmi",
      "ejbModule/META-INF/Schema/SAMPLE.dbxmi",
      "ejbModule/META-INF/Schema/SAMPLE_APP.schxmi",
      "packages.config",
      "Packages.config",
      "nuget.config",
      "NuGet.config",
      "NuGet.Config",
      "Directory.Build.targets",
      "Some.TARGETS",
      "MySolution.slnx",
      "Shared.projitems",
      "Shared.shproj",
      "Native.vcxproj",
      "Database.sqlproj",
      "Web.njsproj",
      "Tool.pyproj",
      "Package.wapproj",
      "rules.ruleset",
      "Project.DotSettings",
      "App.config",
      "app.config",
      "Web.config",
      "Web.Debug.config",
      "App.Release.config"
    })
    void acceptWithValidPaths(String path) {
        assertThat(new XmlParser().accept(Path.of(path))).isTrue();
    }

    @DisabledOnOs(OS.WINDOWS)
    @ParameterizedTest
    @ValueSource(strings = {
      ".xml",
      "foo.xml.",
      "file.cpp",
      "/foo/bar/baz.xml.txt",
      "log4net.config",
      "appsettings.config",
      "webhook.config",
      "build.proj",
      "docker-compose.dcproj"
    })
    void acceptWithInvalidPaths(String path) {
        assertThat(new XmlParser().accept(Path.of(path))).isFalse();
    }

    @Test
    void CRsWithNoLFs() {
        rewriteRun(
          xml(
            "<?xml version=\"1.0\"?>CR<a>CR</a>".replace("CR", "\r")
          )
        );
    }

    @Test
    void utf8SurrogatePairsInComments() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <project>
                  <!-- 👇 Problem below -->
                  <dependency>
                      <groupId>org.example</groupId>
                      <artifactId>example</artifactId>
                  </dependency>
                  <!-- 👆 Problem above -->
              </project>
              """
          )
        );
    }

    @Test
    void utf8SurrogatePairsSimple() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <!-- 👇 -->
              <a></a>
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/7554")
    @Test
    void malformedMissingRootCloseDoesNotThrow() {
        // Inner element is never closed before EOF. Previously threw IndexOutOfBoundsException
        // from advanceCursor when ANTLR error recovery synthesized closing-tag tokens past EOF.
        SourceFile parsed = XmlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
          }), "<root>\n<inner>\n    wrong format\n</root>")
          .findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(ParseError.class);
        assertThat(parsed.printAll()).isEqualTo("<root>\n<inner>\n    wrong format\n</root>");
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/7554")
    @Test
    void malformedUnterminatedEndTagDoesNotThrow() {
        // End-tag missing its '>' before EOF.
        SourceFile parsed = XmlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
          }), "<a></a")
          .findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(ParseError.class);
        assertThat(parsed.printAll()).isEqualTo("<a></a");
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/7554")
    @Test
    void malformedBareAmpersandDoesNotThrow() {
        // A bare '&' (not part of an entity reference) is invalid XML; the original
        // text is preserved by falling back to a ParseError rather than silently dropping it.
        SourceFile parsed = XmlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
          }), "<a>McFarland & Company</a>")
          .findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(ParseError.class);
        assertThat(parsed.printAll()).isEqualTo("<a>McFarland & Company</a>");
    }
}
