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

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.Parser.Input;
import org.openrewrite.SourceFile;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.text.PlainText;
import org.openrewrite.trait.Reference;
import org.openrewrite.xml.format.AutoFormat;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.xml.Assertions.html;
import static org.openrewrite.xml.Assertions.jsp;

class HtmlDocumentsTest implements RewriteTest {

    @DocumentExample
    @Test
    void directivesBeanAndPageAreAllEditable() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new XmlIsoVisitor<>() {
              final XPathMatcher bean = new XPathMatcher("/jsp:useBean");
              final XPathMatcher heading = new XPathMatcher("/html/body/h1");

              @Override
              public Xml.Attribute visitAttribute(Xml.Attribute attribute, ExecutionContext ctx) {
                  Xml.Attribute a = super.visitAttribute(attribute, ctx);
                  return a.withValue(a.getValue().withValue(a.getValueAsString().replace("javax.", "jakarta.")));
              }

              @Override
              public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                  Xml.Tag t = super.visitTag(tag, ctx);
                  if (bean.matches(getCursor())) {
                      return t.withName("web:useBean");
                  }
                  return heading.matches(getCursor()) ? t.withValue("Welcome") : t;
              }
          })),
          jsp(
            """
              <%@ page contentType="text/html" import="javax.servlet.http.HttpSession" %>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <jsp:useBean id="branch" class="x.Branch" scope="request"/>
              <html>
                <body><h1>Hello</h1></body>
              </html>
              """,
            """
              <%@ page contentType="text/html" import="jakarta.servlet.http.HttpSession" %>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <web:useBean id="branch" class="x.Branch" scope="request"/>
              <html>
                <body><h1>Welcome</h1></body>
              </html>
              """
          )
        );
    }

    @Test
    void beanDeclaredBeforeThePage() {
        String source = """
          <%@ page contentType="text/html" %>
          <jsp:useBean id="branch" class="x.Branch" scope="request"/>
          <html>
            <body>x</body>
          </html>
          """;
        assertThat(parse("page.jsp", source)).isInstanceOfSatisfying(Xml.Documents.class, documents -> {
            assertThat(documents.printAll()).isEqualTo(source);
            assertThat(documents.getDocuments())
              .extracting(d -> d.getRoot().getName())
              .containsExactly("jsp:useBean", "html");
            assertThat(documents.getDocuments().get(0).getProlog().getJspDirectives())
              .extracting(Xml.JspDirective::getType)
              .containsExactly("page");
            assertThat(documents.getDocuments().get(documents.getDocuments().size() - 1).getEof()).isEqualTo("\n");
        });
    }

    @Test
    void textInAScriptletBranchBeforeTheRootIsInTheProlog() {
        String source = """
          <%@ page isErrorPage="true" %>
          <% if ("Y".equals(request.getParameter("ajax"))) { %>
          f_error
          <% } else { %>
          <!DOCTYPE HTML PUBLIC "-//W3C//DTD HTML 4.01//EN" "http://www.w3.org/TR/REC-html40/strict.dtd">
          <html>
            <body>An error occurred</body>
          </html>
          <% } %>
          """;
        assertThat(parse("error.jsp", source)).isInstanceOfSatisfying(Xml.Document.class, document -> {
            assertThat(document.printAll()).isEqualTo(source);
            assertThat(document.getRoot().getName()).isEqualTo("html");
            assertThat(document.getProlog().getMisc())
              .extracting(m -> m.getClass().getSimpleName())
              .containsExactly("JspDirective", "JspScriptlet", "CharData", "JspScriptlet", "DocTypeDecl");
        });
    }

    @Test
    void directivesFollowedBySeveralElements() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new XmlIsoVisitor<>() {
              final XPathMatcher div = new XPathMatcher("/div");

              @Override
              public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                  Xml.Tag t = super.visitTag(tag, ctx);
                  return div.matches(getCursor()) ? t.withName("section") : t;
              }
          })),
          jsp(
            """
              <%@ page contentType="text/html" %>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <div>a</div>
              <div>b</div>
              """,
            """
              <%@ page contentType="text/html" %>
              <%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
              <section>a</section>
              <section>b</section>
              """
          )
        );
    }

    @Test
    void textBetweenElementsIsInTheNextProlog() {
        assertThat(parse("a.html", "<b>a</b> and <i>b</i>"))
          .isInstanceOfSatisfying(Xml.Documents.class, documents -> {
              assertThat(documents.printAll()).isEqualTo("<b>a</b> and <i>b</i>");
              assertThat(documents.getDocuments().get(documents.getDocuments().size() - 1).getProlog().getMisc())
                .singleElement()
                .isInstanceOfSatisfying(Xml.CharData.class, text -> {
                    assertThat(text.getPrefix()).isEqualTo(" ");
                    assertThat(text.getText()).isEqualTo("and");
                });
          });
    }

    @Test
    void textAfterTheLastElementIsStillPlainText() {
        assertThat(parse("a.html", "<b>a</b> and <i>b</i> too"))
          .isInstanceOfSatisfying(PlainText.class, text ->
            assertThat(text.getMarkers().findFirst(ParseExceptionResult.class)).hasValueSatisfying(e ->
              assertThat(e.getMessage()).contains("Content after the last element in a.html at line 1, column 23")));
    }

    @Test
    void singleRootPageIsStillADocument() {
        assertThat(parse("page.jsp", """
          <%@ page contentType="text/html" %>
          <html></html>
          <%-- trailing --%>
          """)).isInstanceOf(Xml.Document.class);
    }

    @Test
    void removingTheBeanKeepsTheDirectivesAndLeavesOneDocument() {
        SourceFile page = parse("page.jsp", """
          <%@ page contentType="text/html" %>
          <jsp:useBean id="branch" class="x.Branch"/>
          <html></html>
          """);
        Xml.Tag bean = ((Xml.Documents) page).getDocuments().get(0).getRoot();
        Xml removed = new RemoveContentVisitor<ExecutionContext>(bean, true, true)
          .visitNonNull(page, new InMemoryExecutionContext());
        assertThat(removed).isInstanceOfSatisfying(Xml.Document.class, document -> {
            assertThat(document.getId()).isEqualTo(page.getId());
            assertThat(document.getRoot().getName()).isEqualTo("html");
            assertThat(document.printAll()).isEqualTo("""
              <%@ page contentType="text/html" %>
              <html></html>
              """);
        });
    }

    @Test
    void removeXmlTagBetweenOtherElements() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("/jsp:useBean", null)),
          jsp(
            """
              <%@ page contentType="text/html" %>
              <div>a</div>
              <%-- the bean --%>
              <jsp:useBean id="branch" class="x.Branch"/>
              <div>b</div>
              """,
            """
              <%@ page contentType="text/html" %>
              <div>a</div>
              <%-- the bean --%>
              <div>b</div>
              """
          )
        );
    }

    @Test
    void removeXmlTagThatIsLast() {
        rewriteRun(
          spec -> spec.recipe(new RemoveXmlTag("/jsp:useBean", null)),
          jsp(
            """
              <div>a</div>
              <%-- the bean --%>
              <jsp:useBean id="branch" class="x.Branch"/>
              """,
            """
              <div>a</div>
              <%-- the bean --%>
              """
          )
        );
    }

    @Test
    void autoFormatKeepsTouchingTopLevelElementsTouching() {
        rewriteRun(
          spec -> spec.recipe(new AutoFormat()),
          html(
            """
              <span>a</span><span>b</span>
              <div>
              <p>c</p>
              </div>
              """,
            """
              <span>a</span><span>b</span>
              <div>
                <p>c</p>
              </div>
              """
          )
        );
    }

    @Test
    void semanticallyEqualComparesEveryDocument() {
        assertThat(SemanticallyEqual.areEqual(
          (Xml) parse("a.html", "<b>a</b><i>b</i>"),
          (Xml) parse("a.html", "<b>a</b>\n<i>b</i>"))).isTrue();
        assertThat(SemanticallyEqual.areEqual(
          (Xml) parse("a.html", "<b>a</b><i>b</i>"),
          (Xml) parse("a.html", "<b>a</b><i>c</i>"))).isFalse();
    }

    @Test
    void referencesAreFoundInEveryDocument() {
        SourceFile page = parse("page.jsp", """
          <%@ page import="com.acme.model.Owner" %>
          <jsp:useBean id="cart" class="com.acme.Cart"/>
          <html></html>
          """);
        assertThat(page).isInstanceOf(Xml.Documents.class);
        List<String> found = new ArrayList<>();
        for (Reference reference : ((Xml.Documents) page).getReferences().getReferences()) {
            found.add(reference.getValue());
        }
        assertThat(found).containsExactlyInAnyOrder("com.acme.model.Owner", "com.acme.Cart");
    }

    @Test
    void xPathCountsPositionsAmongAllTopLevelElements() {
        SourceFile page = parse("page.jsp", """
          <jsp:useBean id="bean"/>
          <div id="first"><p>a</p></div>
          <div id="second"><p>b</p></div>
          """);
        assertThat(matches(page, "/div[2]")).containsExactly("div#second");
        assertThat(matches(page, "(/div)[last()]")).containsExactly("div#second");
        assertThat(matches(page, "/div[count(/div) = 2][1]")).containsExactly("div#first");
        assertThat(matches(page, "//p[count(/jsp:useBean) = 1]")).containsExactly("p", "p");
    }

    private static List<String> matches(SourceFile page, String xPath) {
        XPathMatcher matcher = new XPathMatcher(xPath);
        List<String> found = new ArrayList<>();
        new XmlIsoVisitor<List<String>>() {
            @Override
            public Xml.Tag visitTag(Xml.Tag tag, List<String> f) {
                if (matcher.matches(getCursor())) {
                    f.add(tag.getName() + tag.getAttributes().stream()
                      .map(a -> "#" + a.getValueAsString())
                      .reduce("", String::concat));
                }
                return super.visitTag(tag, f);
            }
        }.visit(page, found);
        return found;
    }

    private static SourceFile parse(String path, String source) {
        return XmlParser.builder().build()
          .parseInputs(List.of(Input.fromString(Path.of(path), source)), null, new InMemoryExecutionContext(t -> {
          }))
          .findFirst().orElseThrow();
    }
}
