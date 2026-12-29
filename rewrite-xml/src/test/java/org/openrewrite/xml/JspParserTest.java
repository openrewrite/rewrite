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
package org.openrewrite.xml;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.Parser.Input;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.xml.tree.Content;
import org.openrewrite.xml.tree.Misc;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.xml.Assertions.jsp;
import static org.openrewrite.xml.Assertions.xml;

class JspParserTest implements RewriteTest {

    @Test
    void page() {
        rewriteRun(
          jsp(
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
              """
          )
        );
    }

    @Test
    void scriptlet() {
        rewriteRun(
          jsp(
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
              """
          )
        );
    }

    @Test
    void scriptletStartingWithMinus() {
        rewriteRun(
          jsp(
            "<p><%-- note --%><%-offset; %></p>",
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoot().getContent())
              .hasExactlyElementsOfTypes(Xml.JspComment.class, Xml.JspScriptlet.class))
          )
        );
    }

    @Test
    void expression() {
        rewriteRun(
          jsp(
            """
              <!DOCTYPE html>
              <html>
                <body>
                  <h1>Current time: <%= new java.util.Date() %></h1>
                  <p>Your name: <%= request.getParameter("name") %></p>
                </body>
              </html>
              """
          )
        );
    }

    @Test
    void declaration() {
        rewriteRun(
          jsp(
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
              """
          )
        );
    }

    @Test
    void comment() {
        rewriteRun(
          jsp(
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
              """
          )
        );
    }

    @Test
    void emptyFile() {
        rewriteRun(
          jsp(
            """
              """
          )
        );
    }

    @Test
    void noHtmlContent() {
        rewriteRun(
          jsp(
            """
              <%-- This is a JSP comment that won't appear in the HTML output --%>
              """
          )
        );
    }

    @Test
    void scriptletBeforeHtml() {
        rewriteRun(
          jsp(
            """
              <%-- This is a JSP comment that won't appear in the HTML output --%>
              <% String test = "hello"; %>
              <html></html>
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.JspComment.class,
                  Xml.JspScriptlet.class,
                  Xml.Tag.class);
            })
          )
        );
    }

    @Test
    void directivesInterleaveWithOtherTopLevelMarkup() {
        rewriteRun(
          jsp(
            """
              <%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8"%>
              <%-- Page layout --%>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <% String title = "Home"; %>
              <!DOCTYPE html PUBLIC "-//W3C//DTD HTML 4.01 Transitional//EN" "https://www.w3.org/TR/html4/loose.dtd">
              <html>
              <body>
                <%@ include file="header.jspf" %>
                <h1><%= title %></h1>
              </body>
              </html>
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.JspDirective.class,
                  Xml.JspComment.class,
                  Xml.JspDirective.class,
                  Xml.JspScriptlet.class,
                  Xml.DocTypeDecl.class,
                  Xml.Tag.class);
                Xml.Tag body = doc.getRoot().getChildren().get(0);
                assertThat(body.getContent()).filteredOn(Xml.JspDirective.class::isInstance).singleElement()
                  .isInstanceOfSatisfying(Xml.JspDirective.class, include -> assertThat(include.getType()).isEqualTo("include"));
            })
          )
        );
    }

    @Test
    void jspDirectivesInThePrologOfAnLstFromBefore8131AreReadAsTheyWerePrinted() {
        rewriteRun(
          jsp(
            """
              <%@ page contentType="text/html" %>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <html></html>
              """,
            spec -> spec.afterRecipe(doc -> {
                Xml.JspDirective page = (Xml.JspDirective) doc.getRoots().get(0);
                Xml.JspDirective taglib = (Xml.JspDirective) doc.getRoots().get(1);
                Xml.Prolog prolog = doc.getProlog();
                Xml.Prolog before8131 = new Xml.Prolog(prolog.getId(), prolog.getPrefix(), prolog.getMarkers(),
                  prolog.getXmlDecl(), List.of(), List.of(page, taglib));

                assertReadAsPrinted(olderDocument(doc, before8131, doc.getRoot()), doc.printAll(), 2);
            })
          )
        );
    }

    @Test
    void jspElementsInThePrologOfAnLstFrom8131Through8137AreReadAsTheyWerePrinted() {
        rewriteRun(
          jsp(
            """
              <%-- header --%>
              <%@ page contentType="text/html" %>
              <% String title = "Home"; %>
              <html></html>
              """,
            spec -> spec.afterRecipe(doc -> {
                List<Misc> beforeRoot = doc.getRoots().subList(0, 3).stream().map(Misc.class::cast).toList();
                Xml.Prolog prolog = doc.getProlog();
                Xml.Prolog from8131 = new Xml.Prolog(prolog.getId(), prolog.getPrefix(), prolog.getMarkers(),
                  prolog.getXmlDecl(), beforeRoot, null);

                assertReadAsPrinted(olderDocument(doc, from8131, doc.getRoot()), doc.printAll(), 1);
            })
          )
        );
    }

    private static void assertReadAsPrinted(Xml.Document older, String printed, int directives) {
        assertThat(older.printAll()).isEqualTo(printed);
        assertThat(older.getRoots()).containsExactly(older.getRoot());

        List<Xml.JspDirective> visited = new ArrayList<>();
        Xml.Document unchanged = (Xml.Document) new XmlVisitor<Integer>() {
            @Override
            public Xml visitJspDirective(Xml.JspDirective directive, Integer p) {
                visited.add(directive);
                return super.visitJspDirective(directive, p);
            }
        }.visitNonNull(older, 0);
        assertThat(visited).hasSize(directives);
        assertThat(unchanged).isSameAs(older);

        Xml.Document edited = (Xml.Document) new XmlVisitor<Integer>() {
            @Override
            public Xml visitJspDirective(Xml.JspDirective directive, Integer p) {
                return "page".equals(directive.getType()) ? directive.withType("include") : directive;
            }
        }.visitNonNull(older, 0);
        assertThat(edited.printAll()).isEqualTo(printed.replace("<%@ page", "<%@ include"));
    }

    private static Xml.Document olderDocument(Xml.Document doc, Xml.Prolog prolog, Xml.Tag root) {
        return new Xml.Document(doc.getId(), doc.getSourcePath(), doc.getPrefix(), doc.getMarkers(),
          doc.getCharset().name(), doc.isCharsetBomMarked(), doc.getChecksum(), doc.getFileAttributes(), prolog, root,
          doc.getEof());
    }

    @Test
    void mixedElements() {
        rewriteRun(
          jsp(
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
              """
          )
        );
    }

    @Test
    void htmlVoidElement() {
        rewriteRun(
          jsp(
            """
              <html lang="en">
              <body>
              	<br>
              	Message
              	<br>
              </body>
              </html>
              """
          )
        );
    }

    @Test
    void htmlVoidElementsWithAttributes() {
        rewriteRun(
          jsp(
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
              """
          )
        );
    }

    @Test
    void framesetWithUnclosedFrames() {
        rewriteRun(
          jsp(
            """
              <html>
                <frameset cols="20%,80%">
                  <frame src="menu.jsp">
                  <frame src="content.jsp">
                </frameset>
              </html>
              """,
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoot().getChildren().getFirst().getChildren())
              .extracting(Xml.Tag::getName).containsExactly("frame", "frame"))
          )
        );
    }

    @Test
    void springBootWelcomePage() {
        rewriteRun(
          jsp(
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
              """
          )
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

    @Test
    void htmlClosingTagsMatchIgnoringCase() {
        rewriteRun(
          jsp(
            "<TABLE><TR><TD>cell</td></tr></table>"
          )
        );
    }

    @Test
    void fragmentIsParsedAsHtml() {
        rewriteRun(
          xml(
            """
              <%@ page pageEncoding="UTF-8" %>
              <nav class=main><a href="/">Home</a><br><input disabled></nav>
              """,
            spec -> spec.path("WEB-INF/jspf/header.jspf").afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots().get(0)).isInstanceOfSatisfying(Xml.JspDirective.class, directive -> {
                    assertThat(directive.getType()).isEqualTo("page");
                    assertThat(directive.getBeforeTypePrefix()).isEqualTo(" ");
                    assertThat(directive.getAttributes()).singleElement().satisfies(attribute -> {
                        assertThat(attribute.getKeyAsString()).isEqualTo("pageEncoding");
                        assertThat(attribute.getValueAsString()).isEqualTo("UTF-8");
                    });
                    assertThat(directive.getBeforeDirectiveEndPrefix()).isEqualTo(" ");
                });
                assertThat(doc.getRoot().getName()).isEqualTo("nav");
                assertThat(doc.getRoot().getPrefix()).isEqualTo("\n");
            })
          )
        );
    }

    @Test
    void tagFileIsParsedAsHtml() {
        rewriteRun(
          xml(
            """
              <%@ tag body-content="scriptless" %>
              <%@ attribute name="field" required="true" %>
              <label for="${field}"><jsp:doBody/></label>
              <input type="text" id="${field}" name="${field}">
              """,
            spec -> spec.path("WEB-INF/tags/field.tag").afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.JspDirective.class,
                  Xml.JspDirective.class,
                  Xml.Tag.class,
                  Xml.Tag.class
                );
                assertThat(doc.getRoot().getName()).isEqualTo("label");
            })
          )
        );
    }

    @Test
    void jspDirectivesAreReplacedWhereTheyStand() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new XmlIsoVisitor<>() {
              @Override
              public Xml.JspDirective visitJspDirective(Xml.JspDirective jspDirective, ExecutionContext ctx) {
                  Xml.JspDirective j = super.visitJspDirective(jspDirective, ctx);
                  return "taglib".equals(j.getType()) ?
                    j.withAttributes(ListUtils.map(j.getAttributes(), a -> "uri".equals(a.getKeyAsString()) ?
                      a.withValue(a.getValue().withValue("jakarta.tags.core")) : a)) : j;
              }
          })),
          jsp(
            """
              <%-- header --%>
              <%@ page contentType="text/html" %>
              <!DOCTYPE html>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <html></html>
              """,
            """
              <%-- header --%>
              <%@ page contentType="text/html" %>
              <!DOCTYPE html>
              <%@ taglib prefix="c" uri="jakarta.tags.core" %>
              <html></html>
              """,
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
              Xml.JspComment.class,
              Xml.JspDirective.class,
              Xml.DocTypeDecl.class,
              Xml.JspDirective.class,
              Xml.Tag.class))
          )
        );
    }

    @Test
    void jspInScriptAndTitleIsText() {
        rewriteRun(
          jsp(
            """
              <%@ taglib prefix="c" uri="jakarta.tags.core" %>
              <%@ taglib prefix="fmt" uri="jakarta.tags.fmt" %>
              <html>
              <head><title><fmt:message key="title"/></title></head>
              <body><script>var x = '<c:out value="${foo}"/>'; if (a < b && ok?x<y:z) { go(<%= n %>); }</script></body>
              </html>
              """,
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag title = doc.getRoot().getChildren().get(0).getChildren().get(0);
                assertThat(title.getContent()).singleElement()
                  .isInstanceOfSatisfying(Xml.CharData.class,
                    text -> assertThat(text.getText()).isEqualTo("<fmt:message key=\"title\"/>"));
                Xml.Tag script = doc.getRoot().getChildren().get(1).getChildren().get(0);
                assertThat(script.getContent()).singleElement()
                  .isInstanceOfSatisfying(Xml.CharData.class, text -> assertThat(text.getText())
                    .isEqualTo("var x = '<c:out value=\"${foo}\"/>'; if (a < b && ok?x<y:z) { go(<%= n %>); }"));
            })
          )
        );
    }

    @Test
    void removingAJspDirectiveLeavesTheOthersInPlace() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new XmlIsoVisitor<>() {
              @Override
              public Xml.@Nullable JspDirective visitJspDirective(Xml.JspDirective jspDirective, ExecutionContext ctx) {
                  return "taglib".equals(jspDirective.getType()) ? null : super.visitJspDirective(jspDirective, ctx);
              }
          })),
          jsp(
            """
              <%@ page language="java" %>
              <!-- c -->
              <%@ taglib prefix="c" uri="x" %>
              <html></html>
              """,
            """
              <%@ page language="java" %>
              <!-- c -->
              <html></html>
              """
          )
        );
    }

    @Test
    void addedJspDirectiveFollowsTheLastOne() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new XmlIsoVisitor<>() {
              @Override
              public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                  Xml.Document d = (Xml.Document) super.visitDocument(document, ctx);
                  List<Content> roots = d.getRoots();
                  int afterLastDirective = 0;
                  for (int i = 0; i < roots.size(); i++) {
                      if (roots.get(i) instanceof Xml.JspDirective) {
                          if ("include".equals(((Xml.JspDirective) roots.get(i)).getType())) {
                              return d;
                          }
                          afterLastDirective = i + 1;
                      }
                  }
                  return d.withRoots(ListUtils.insert(roots, include().withPrefix("\n"), afterLastDirective));
              }
          })),
          jsp(
            """
              <%@ page language="java" %>
              <%@ taglib prefix="c" uri="x" %>
              <!-- c -->
              <html></html>
              """,
            """
              <%@ page language="java" %>
              <%@ taglib prefix="c" uri="x" %>
              <%@ include file="x.jspf" %>
              <!-- c -->
              <html></html>
              """
          )
        );
    }

    @Test
    void beanDeclaredBeforeThePage() {
        rewriteRun(
          jsp(
            """
              <%@ page contentType="text/html" %>
              <jsp:useBean id="branch" class="x.Branch" scope="request"/>
              <html>
                <body>x</body>
              </html>
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).filteredOn(Xml.Tag.class::isInstance)
                  .extracting(r -> ((Xml.Tag) r).getName())
                  .containsExactly("jsp:useBean", "html");
                assertThat(doc.getRoot().getName()).isEqualTo("jsp:useBean");
            })
          )
        );
    }

    @Test
    void customTagBeforeThePage() {
        rewriteRun(
          jsp(
            """
              <%@ taglib uri="webtag" prefix="web" %>
              <web:useBean id="branch" className="x.Branch" />
              <web:html>
                <web:body/>
              </web:html>
              """,
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoots()).filteredOn(Xml.Tag.class::isInstance)
              .extracting(r -> ((Xml.Tag) r).getName())
              .containsExactly("web:useBean", "web:html"))
          )
        );
    }

    @Test
    void textBetweenScriptletsBeforeThePage() {
        rewriteRun(
          jsp(
            """
              <%@ page isErrorPage="true" %>
              <% if ("Y".equals(request.getParameter("ajax"))) { %>
              f_error
              <% } else { %>
              <!DOCTYPE HTML PUBLIC "-//W3C//DTD HTML 4.01//EN" "http://www.w3.org/TR/REC-html40/strict.dtd">
              <html>
                <body>An error occurred</body>
              </html>
              <% } %>
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.JspDirective.class,
                  Xml.JspScriptlet.class,
                  Xml.CharData.class,
                  Xml.JspScriptlet.class,
                  Xml.DocTypeDecl.class,
                  Xml.Tag.class,
                  Xml.JspScriptlet.class);
                assertThat(((Xml.CharData) doc.getRoots().get(2)).getText()).isEqualTo("f_error");
                assertThat(doc.getRoot().getName()).isEqualTo("html");
                assertThat(doc.getEof()).isEmpty();
            })
          )
        );
    }

    @Test
    void fragmentOfSeveralElementsKeepsItsDirectives() {
        rewriteRun(
          jsp(
            """
              <%@ page contentType="text/html" %>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <div>a</div>
              <div>b</div>
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.JspDirective.class,
                  Xml.JspDirective.class,
                  Xml.Tag.class,
                  Xml.Tag.class);
            })
          )
        );
    }

    @Test
    void directiveBetweenTopLevelElements() {
        rewriteRun(
          jsp(
            """
              <%@ page contentType="text/html" %>
              <div>a</div>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <div>b</div>
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.JspDirective.class,
                  Xml.Tag.class,
                  Xml.JspDirective.class,
                  Xml.Tag.class);
            })
          )
        );
    }

    @Test
    void scriptletsAroundThePageAreRoots() {
        rewriteRun(
          jsp(
            """
              <% if (ok) { %>
              <div>a</div>
              <% } %>
              <%-- end --%>
              <!-- after -->
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.JspScriptlet.class,
                  Xml.Tag.class,
                  Xml.JspScriptlet.class,
                  Xml.JspComment.class,
                  Xml.Comment.class);
                assertThat(doc.getEof()).isEmpty();
            })
          )
        );
    }

    @Test
    void topLevelElementsMatchAbsoluteXPath() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("/jsp:useBean", "scope", "session", null, null)),
          jsp(
            """
              <jsp:useBean id="branch" class="x.Branch" scope="request"/>
              <html>
                <body><jsp:useBean id="inner" class="x.Inner" scope="request"/></body>
              </html>
              """,
            """
              <jsp:useBean id="branch" class="x.Branch" scope="session"/>
              <html>
                <body><jsp:useBean id="inner" class="x.Inner" scope="request"/></body>
              </html>
              """
          )
        );
    }

    @Test
    void laterTopLevelElementMatchesAbsoluteXPath() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("/html/body", "class", "home", null, null)),
          jsp(
            """
              <jsp:useBean id="branch" class="x.Branch"/>
              <html>
                <body class="main"></body>
              </html>
              """,
            """
              <jsp:useBean id="branch" class="x.Branch"/>
              <html>
                <body class="home"></body>
              </html>
              """
          )
        );
    }

    @Test
    void absolutePredicatesSeeOtherTopLevelElements() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("/jsp:useBean[/html/head/title='Home']", "scope", "session", null, null)),
          jsp(
            """
              <jsp:useBean id="branch" class="x.Branch" scope="request"/>
              <html>
                <head><title>Home</title></head>
              </html>
              """,
            """
              <jsp:useBean id="branch" class="x.Branch" scope="session"/>
              <html>
                <head><title>Home</title></head>
              </html>
              """
          )
        );
    }

    @Test
    void countSeesEveryTopLevelElement() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("/html/body[count(/jsp:useBean)=2]", "class", "home", null, null)),
          jsp(
            """
              <jsp:useBean id="a" class="x.A"/>
              <jsp:useBean id="b" class="x.B"/>
              <html>
                <body class="main"></body>
              </html>
              """,
            """
              <jsp:useBean id="a" class="x.A"/>
              <jsp:useBean id="b" class="x.B"/>
              <html>
                <body class="home"></body>
              </html>
              """
          )
        );
    }

    @Test
    void positionAmongTopLevelElements() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("/jsp:useBean[2]", "scope", "session", null, null)),
          jsp(
            """
              <jsp:useBean id="a" class="x.A" scope="request"/>
              <jsp:useBean id="b" class="x.B" scope="request"/>
              <html></html>
              """,
            """
              <jsp:useBean id="a" class="x.A" scope="request"/>
              <jsp:useBean id="b" class="x.B" scope="session"/>
              <html></html>
              """
          )
        );
    }

    @Test
    void filterExpressionSelectsAmongTopLevelElements() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("(/jsp:useBean)[last()]", "scope", "session", null, null)),
          jsp(
            """
              <jsp:useBean id="a" class="x.A" scope="request"/>
              <jsp:useBean id="b" class="x.B" scope="request"/>
              <html></html>
              """,
            """
              <jsp:useBean id="a" class="x.A" scope="request"/>
              <jsp:useBean id="b" class="x.B" scope="session"/>
              <html></html>
              """
          )
        );
    }

    @Test
    void removeTopLevelElement() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("/jsp:useBean", null)),
          jsp(
            """
              <%@ page contentType="text/html" %>
              <jsp:useBean id="branch" class="x.Branch"/>
              <html></html>
              """,
            """
              <%@ page contentType="text/html" %>
              <html></html>
              """
          )
        );
    }

    @Test
    void textWithoutAnyElement() {
        rewriteRun(
          jsp(
            """
              <%@ page contentType="application/json" %>
              {"name": "<%= name %>"}
              """,
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoots())
              .hasExactlyElementsOfTypes(
                Xml.JspDirective.class,
                Xml.CharData.class,
                Xml.JspExpression.class,
                Xml.CharData.class))
          )
        );
    }

    @Test
    void commentsAndDoctypeBeforeTheFirstJspElementAreRoots() {
        rewriteRun(
          jsp(
            """
              <!-- header -->
              <!DOCTYPE html>
              <%@ page contentType="text/html" %>
              <html></html>
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.Comment.class,
                  Xml.DocTypeDecl.class,
                  Xml.JspDirective.class,
                  Xml.Tag.class);
            })
          )
        );
    }

    private static Xml.JspDirective include() {
        return (Xml.JspDirective) ((Xml.Document) XmlParser.builder().build()
          .parseInputs(List.of(Input.fromString(Path.of("snippet.jsp"), "<%@ include file=\"x.jspf\" %><x/>")),
            null, new InMemoryExecutionContext()).findFirst().orElseThrow())
          .getRoots().get(0);
    }

    @Test
    void elementsPairedAcrossConditionalBlocks() {
        rewriteRun(
          jsp(
            """
              <div id="page">
                <c:if test="${boxed}"><div class="box"></c:if>
                <p>text</p>
                <c:if test="${boxed}"></div></c:if>
              </div>
              """,
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag page = doc.getRoot();
                assertThat(page.getClosing()).isNotNull();
                assertThat(page.getChildren()).extracting(Xml.Tag::getName).containsExactly("c:if", "p", "c:if");
                assertThat(page.getChildren()).allSatisfy(tag ->
                  assertThat(tag.getClosing().getName()).isEqualTo(tag.getName()));
            })
          )
        );
    }

    @Test
    void headerAndFooterOfOtherPages() {
        rewriteRun(
          jsp(
            """
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <html>
              <body>
              <div class="content">
              """,
            spec -> spec.path("header.jsp")
          ),
          jsp(
            """
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              </div>
              <c:out value="${footer}"/>
              </body>
              </html>
              """,
            spec -> spec.path("footer.jsp").afterRecipe(doc -> {
                assertThat(doc.getRoots()).first().isInstanceOf(Xml.JspDirective.class);
                assertThat(doc.getRoot().getName()).isEqualTo("c:out");
            })
          )
        );
    }

    @Test
    void jspBetweenAttributes() {
        rewriteRun(
          jsp(
            """
              <select>
                <option value="1" <c:if test="${a > 'b'}">selected="selected"</c:if>>One</option>
                <option value="2" <% if (a > b) { %>selected<% } %>>Two</option>
                <option value="3" <%= a > b ? "selected" : "" %> class="c">Three</option>
                <option value="4" ${a eq "b" ? 'selected="selected"' : ''}>Four</option>
                <option <%-- a > b --%> data-<%= name %>="x" ${attributes}/>
              </select>
              """,
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoot().getChildren())
              .extracting(option -> option.getAttributes().stream().map(Xml.Attribute::getKeyAsString).toList())
              .containsExactly(
                List.of("value", "<c:if test=\"${a > 'b'}\">", "selected", "</c:if>"),
                List.of("value", "<% if (a > b) { %>", "selected", "<% } %>"),
                List.of("value", "<%= a > b ? \"selected\" : \"\" %>", "class"),
                List.of("value", "${a eq \"b\" ? 'selected=\"selected\"' : ''}"),
                List.of("<%-- a > b --%>", "data-<%= name %>", "${attributes}")
              ))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "\"<%= request.getAttribute(\"id\") %>\"",
      "\"${fn:replace(id, \"a\", '}')}\"",
      "\"<c:url value=\"/x\"/>\"",
      "\"<c:if test=\"${x > \"1\"}\">y</c:if>\"",
      "'<c:out value='${x}'/>'",
      "<%= request.getAttribute(\"id\") %>",
      "${x eq \"y z\"}",
      "\"a ${ b\"",
      "\"a <% b\"",
      "\"a <c:d b\"",
      "\"C:\\\"",
    })
    void quotesOfJspInAnAttributeValue(String value) {
        rewriteRun(
          jsp(
            "<div><a href=%s class=\"b\">text</a></div>".formatted(value),
            spec -> spec.afterRecipe(doc -> {
                List<Xml.Attribute> attributes = doc.getRoot().getChild("a").orElseThrow().getAttributes();
                assertThat(attributes).extracting(Xml.Attribute::getKeyAsString).containsExactly("href", "class");
                assertThat(attributes.get(0).getValueAsString()).isEqualTo(
                  value.startsWith("\"") || value.startsWith("'") ? value.substring(1, value.length() - 1) : value);
            })
          )
        );
    }

    @Test
    void escapedQuotesInACustomTagAttribute() {
        rewriteRun(
          jsp(
            """
              <c:if test="${status == \\"\\"}"><c:set var="selected" value="selected=\\"selected\\""/></c:if>
              """,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getRoot().getAttributes().get(0).getValueAsString()).isEqualTo("${status == \\\"\\\"}");
                assertThat(doc.getRoot().getChildren().get(0).getAttributes()).extracting(Xml.Attribute::getValueAsString)
                  .containsExactly("selected", "selected=\\\"selected\\\"");
            })
          )
        );
    }

    @Test
    void xmlDeclarationAfterADirective() {
        rewriteRun(
          jsp(
            """
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <?xml version="1.0" encoding="UTF-8" ?>
              <html></html>
              """
          )
        );
    }
}
