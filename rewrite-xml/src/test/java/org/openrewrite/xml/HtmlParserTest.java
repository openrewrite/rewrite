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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.Parser.Input;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.marker.Markers;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.text.PlainText;
import org.openrewrite.tree.ParseError;
import org.openrewrite.xml.marker.HtmlImpliedClose;
import org.openrewrite.xml.marker.HtmlVoidElement;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.xml.Assertions.html;
import static org.openrewrite.xml.Assertions.xml;

class HtmlParserTest implements RewriteTest {

    @DocumentExample
    @Test
    void pageUsingEverything() {
        rewriteRun(
          html(
            """
              <!DOCTYPE html>
              <html lang=en>
              <head>
                <meta charset=utf-8>
                <title>Tom & Jerry</title>
                <script>
                  if (a < b && c) { document.write("<p>x</p>"); }
                </script>
              </head>
              <body class=home>
                <ul>
                  <li>One
                  <li *ngIf="x" (click)="go()">Two
                </ul>
                <input type=checkbox checked disabled>
                <textarea>a < b</textarea>
                <button onclick="if(a<b) go()">go</button>
                <p>last
              """
          )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "misnested.html | <div><b><i>x</b></i></div>",
      "conditional.jsp | <div><% if (x) { %><a href=\"/x\"><% } else { %><span><% } %>text<% if (x) { %></a><% } else { %></span><% } %></div>",
    })
    void toleratesMismatchedClosingTagsThatStillBalance(String path, String source) {
        rewriteRun(
          xml(source, spec -> spec.path(path))
        );
    }

    @Test
    void unclosedElementEndsWithTheElementItIsIn() {
        rewriteRun(
          html(
            """
              <table><tr><td>
                <label><details><summary>Request</summary></label>
              </td></tr></table>
              """,
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag label = doc.getRoot().getChild("tr").flatMap(tr -> tr.getChild("td"))
                  .flatMap(td -> td.getChild("label")).orElseThrow();
                assertThat(label.getClosing()).isNotNull();
                Xml.Tag details = label.getChild("details").orElseThrow();
                assertThat(details.getClosing()).isNull();
                assertThat(details.getMarkers().findFirst(HtmlImpliedClose.class)).isPresent();
                assertThat(details.getChild("summary")).isPresent();
            })
          )
        );
    }

    @Test
    void unclosedElementEndsWithThePage() {
        rewriteRun(
          html(
            """
              <html><body>
              <div class="page"><div class="content">
                <p>text
              """,
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoot().getChild("body")
              .flatMap(body -> body.getChild("div")).flatMap(page -> page.getChild("div"))
              .flatMap(content -> content.getChild("p"))).isPresent())
          )
        );
    }

    @Test
    void endTagEndsTheElementItNamesWhenMisnested() {
        rewriteRun(
          html(
            "<div><b><i>x</b></i></div>",
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag b = doc.getRoot().getChild("b").orElseThrow();
                assertThat(b.getClosing().getName()).isEqualTo("b");
                assertThat(b.getChild("i").orElseThrow().getClosing()).isNull();
                assertThat(doc.getRoot().getContent()).last()
                  .isInstanceOfSatisfying(Xml.CharData.class, text -> assertThat(text.getText()).isEqualTo("</i>"));
            })
          )
        );
    }

    @Test
    void endTagInATableDoesNotEndAnElementAroundTheTable() {
        rewriteRun(
          html(
            "<div><table><tr><td>x</div></td></tr></table><p>y</p></div>",
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoot().getChildren())
              .extracting(Xml.Tag::getName).containsExactly("table", "p"))
          )
        );
    }

    @Test
    void renamingAnUnclosedElementLeavesItUnclosed() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new XmlIsoVisitor<>() {
              @Override
              public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                  Xml.Tag t = super.visitTag(tag, ctx);
                  return "div".equals(t.getName()) ? t.withName("main") : t;
              }
          })),
          html(
            "<body><div><p>text</p></body>",
            "<body><main><p>text</p></body>"
          )
        );
    }

    @Test
    void booleanAttributes() {
        rewriteRun(
          html(
            """
              <form>
                <input type="checkbox" checked disabled>
                <input  required   name="q" readonly/>
              </form>
              """
          )
        );
    }

    @Test
    void booleanAttributeReadsAsTrue() {
        rewriteRun(
          html(
            "<input checked name=q>",
            spec -> spec.afterRecipe(doc -> {
                List<Xml.Attribute> attributes = doc.getRoot().getAttributes();
                assertThat(attributes).extracting(Xml.Attribute::getKeyAsString).containsExactly("checked", "name");
                assertThat(attributes).extracting(Xml.Attribute::getValueAsString).containsExactly("true", "q");
            })
          )
        );
    }

    @Test
    void booleanAttributeIsStillAnErrorInXml() {
        assertThat(parse("a.xml", "<input checked/>")).isInstanceOf(ParseError.class);
    }

    @Test
    void frameIsAVoidElement() {
        rewriteRun(
          html(
            """
              <html>
                <frameset cols="20%,80%">
                  <frame src="menu.jsp">
                  <frame src="content.jsp">
                </frameset>
              </html>
              """,
            spec -> spec.path("frames.html").afterRecipe(doc -> {
                Xml.Tag frameset = doc.getRoot().getChildren().getFirst();
                assertThat(frameset.getChildren()).extracting(Xml.Tag::getName).containsExactly("frame", "frame");
                assertThat(frameset.getChildren()).allSatisfy(frame ->
                  assertThat(frame.getMarkers().findFirst(HtmlVoidElement.class)).isPresent());
            })
          ),
          html("<frameset><frame src=\"a\"></frame></frameset>", spec -> spec.path("explicit.html")),
          xml("<frameset><frame src=\"a\"></frame></frameset>", spec -> spec.path("frames.xml"))
        );
    }

    @Test
    void unclosedFrameIsStillAnErrorInXml() {
        assertThat(parse("frames.xml", "<frameset><frame src=\"a\"></frameset>")).isInstanceOf(ParseError.class);
    }

    @Test
    void unquotedAttributes() {
        rewriteRun(
          html(
            """
              <div class=main id=x-1 data-url=/a/b?c=d&e=f>
                <a href=https://example.com/>link</a>
                <p class = spaced >text</p>
              </div>
              """,
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoot().getAttributes())
              .extracting(a -> a.getValue().getQuote(), Xml.Attribute::getValueAsString)
              .containsExactly(
                tuple(Xml.Attribute.Value.Quote.None, "main"),
                tuple(Xml.Attribute.Value.Quote.None, "x-1"),
                tuple(Xml.Attribute.Value.Quote.None, "/a/b?c=d&e=f")))
          )
        );
    }

    @Test
    void scriptContentIsRawTextUpToItsEndTag() {
        rewriteRun(
          html(
            """
              <html>
              <head>
                <script>if (a < b && c) { x = "</p>"; }</script>
                <script type="text/javascript">
                  for (var i = 0; i < 10; i++) { if (i < 5 && i > 2) go(); }
                </script>
                <style>a > b { color: red }</style>
              </head>
              </html>
              """,
            spec -> spec.afterRecipe(doc -> {
                List<Xml.Tag> head = doc.getRoot().getChildren().get(0).getChildren();
                assertThat(head).extracting(Xml.Tag::getName).containsExactly("script", "script", "style");
                assertThat(head).allSatisfy(element -> assertThat(element.getContent()).singleElement()
                  .isInstanceOf(Xml.CharData.class));
                assertThat(head).extracting(t -> ((Xml.CharData) t.getContent().get(0)).getText()).containsExactly(
                  "if (a < b && c) { x = \"</p>\"; }",
                  "for (var i = 0; i < 10; i++) { if (i < 5 && i > 2) go(); }",
                  "a > b { color: red }");
            })
          )
        );
    }

    @Test
    void lessThanInAttributeValue() {
        rewriteRun(
          html(
            """
              <button onclick="if(a<b) go()" title='x < y'>go</button>
              """
          )
        );
    }

    @Test
    void lessThanInTextarea() {
        rewriteRun(
          html(
            """
              <form><textarea name="t">a < b && c</textarea></form>
              """
          )
        );
    }

    @Test
    void lessThanInTitle() {
        rewriteRun(
          html(
            """
              <html><head><title>Find functions returning `CompletableFuture<T>`</title></head></html>
              """
          )
        );
    }

    @Test
    void lessThanBeforeCharacterThatCannotBeginMarkup() {
        rewriteRun(
          html(
            """
              <p>x <- y, a<-b, (1<)</p>
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "<p>x <é y</p>",
      "<p>x <_y and <:z</p>",
      "<p>x </ y and </3 and </></p>",
      "<p>x <!foo> y</p>",
      "<p>x &×; y</p>",
      "<p>%x; y</p>",
      "<p>x <? y and <?= z</p>"
    })
    void lessThanOrAmpersandTheHtmlTokenizerReadsAsTextIsText(String source) {
        rewriteRun(
          html(
            source,
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getRoot().getName()).isEqualTo("p");
                assertThat(doc.getRoot().getContent()).allSatisfy(c -> assertThat(c).isInstanceOf(Xml.CharData.class));
            })
          )
        );
    }

    @Test
    void lessThanBangIsMarkupOnlyForCommentDoctypeOrCdata() {
        rewriteRun(
          html(
            "<!doctype html><p>a <!-- note --> b <![CDATA[c]]> d <!foo> e</p>",
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getRoots().get(0))
                  .isInstanceOfSatisfying(Xml.DocTypeDecl.class, doctype -> assertThat(doctype.getName().getName()).isEqualTo("html"));
                assertThat(doc.getRoot().getContent()).satisfiesExactly(
                  text -> assertThat(text).isInstanceOfSatisfying(Xml.CharData.class,
                    c -> assertThat(c.getText()).isEqualTo("a")),
                  comment -> assertThat(comment).isInstanceOfSatisfying(Xml.Comment.class,
                    c -> assertThat(c.getText()).isEqualTo(" note ")),
                  text -> assertThat(text).isInstanceOfSatisfying(Xml.CharData.class,
                    c -> assertThat(c.getText()).isEqualTo("b")),
                  cdata -> assertThat(cdata).isInstanceOfSatisfying(Xml.CharData.class, c -> {
                      assertThat(c.isCdata()).isTrue();
                      assertThat(c.getText()).isEqualTo("c");
                  }),
                  text -> assertThat(text).isInstanceOfSatisfying(Xml.CharData.class,
                    c -> assertThat(c.getText()).isEqualTo("d")),
                  bogusComment -> assertThat(bogusComment).isInstanceOfSatisfying(Xml.CharData.class,
                    c -> assertThat(c.getText()).isEqualTo("<!foo> e")));
            })
          )
        );
    }

    @Test
    void loneAmpersand() {
        rewriteRun(
          html(
            """
              <div>
                <p>Tom & Jerry &amp; friends &#169; &copy 2024, a < b, 1 <2 & more</p>
                <p>AT&T</p>
              </div>
              """
          )
        );
    }

    @Test
    void closingTagsLeftOff() {
        rewriteRun(
          html(
            """
              <html>
              <body>
              <ul>
                <li>one
                <li>two
                <li>three <b>bold</b>
              </ul>
              <p>a
              <p>b
              <div>c</div>
              <table>
                <tr><td>1<td>2
                <tr><td>3<td>4
              </table>
              <dl><dt>t<dd>d<dt>u<dd>e</dl>
              <select><option>a<option>b</select>
            """
          )
        );
    }

    @Test
    void impliedCloseStructure() {
        rewriteRun(
          html(
            "<div><ul><li>one<li>two</ul><p>a<p>b</div>",
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag div = doc.getRoot();
                assertThat(div.getChildren()).extracting(Xml.Tag::getName).containsExactly("ul", "p", "p");
                assertThat(div.getChildren().subList(1, 3)).extracting(Xml.Tag::getValue)
                  .containsExactly(Optional.of("a"), Optional.of("b"));

                Xml.Tag ul = div.getChildren().get(0);
                assertThat(ul.getContent()).hasSize(2);
                assertThat(ul.getChildren()).extracting(Xml.Tag::getValue)
                  .containsExactly(Optional.of("one"), Optional.of("two"));
                assertThat(div.getChildren().subList(1, 3)).allSatisfy(this::assertImpliedClose);
                assertThat(ul.getChildren()).allSatisfy(this::assertImpliedClose);
            })
          )
        );
    }

    @Test
    void missingBodyAndHtmlEndTags() {
        rewriteRun(
          html(
            """
              <html>
              <head><title>t</title>
              <body>
              <p>hello
              """
          )
        );
    }

    @Test
    void frameworkAttributeSyntax() {
        rewriteRun(
          html(
            """
              <div *ngIf="show" [title]="t" (click)="go($event)" @click="go" :prop="x" #ref [(ngModel)]="m"
                   v-on:click.prevent="go" v-bind:foo="bar" x-data>
                <my-comp [input]="a" (output)="b()"></my-comp>
              </div>
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "<div class=\"a></div>",
      "<div class=\"a\" \"></div>",
      "<div <span></div>",
      "<div",
    })
    void stillRejectsGenuinelyBrokenMarkup(String source) {
        assertThat(parse("a.html", source)).isInstanceOf(ParseError.class);
    }

    @Test
    void strictXmlIsUnaffectedByHtmlRules() {
        assertThat(parse("a.xml", "<a b=\"{{ \"x\" }}\"/>")).isInstanceOf(ParseError.class);
        assertThat(parse("a.xml", "<a><li>x<li>y</a>")).isInstanceOf(ParseError.class);
        assertThat(parse("a.xml", "<a><b></a>")).isInstanceOf(ParseError.class);
        assertThat(parse("a.xml", "<a></b></a>")).isInstanceOf(ParseError.class);
        assertThat(parse("a.xml", "<a><b ${x}/></a>")).isInstanceOf(ParseError.class);
    }

    @Test
    void whitespaceAfterImpliedEndTagPrefixesWhatFollows() {
        rewriteRun(
          html(
            """
              <ul>
                <li>a
                <li>b
              </ul>
              """,
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag ul = doc.getRoot();
                assertThat(ul.getChildren()).hasSize(2).allSatisfy(li -> {
                    assertThat(li.getPrefix()).isEqualTo("\n  ");
                    assertThat(li.getContent()).singleElement()
                      .isInstanceOfSatisfying(Xml.CharData.class, text -> assertThat(text.getAfterText()).isEmpty());
                });
                assertThat(ul.getClosing()).isNotNull()
                  .extracting(Xml.Tag.Closing::getPrefix).isEqualTo("\n");
            })
          )
        );
    }

    @Test
    void startTagEndsAnOpenElementBelowOthersWithoutEndTags() {
        rewriteRun(
          html(
            "<div><ul><li><p>one<li>two</ul><table><tr><td><p>x<td>y</table></div>",
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag div = doc.getRoot();
                assertThat(div.getChildren().get(0).getChildren()).extracting(Xml.Tag::getName).containsExactly("li", "li");
                Xml.Tag tr = div.getChildren().get(1).getChildren().get(0);
                assertThat(tr.getChildren()).extracting(Xml.Tag::getName).containsExactly("td", "td");
            })
          )
        );
    }

    @Test
    void nestedListStaysInsideItsListItem() {
        rewriteRun(
          html(
            "<ul><li>a<ul><li>b</ul><li>c</ul>",
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag outer = doc.getRoot();
                assertThat(outer.getChildren()).extracting(Xml.Tag::getName).containsExactly("li", "li");
                assertThat(outer.getChildren().get(0).getChildren()).extracting(Xml.Tag::getName).containsExactly("ul");
            })
          )
        );
    }

    @Test
    void trailingControlZIsAllowed() {
        rewriteRun(
          html("<html></html>\n\u001A")
        );
    }

    @Test
    void tablePartsWhoseEndTagsAreLeftOffAreSiblings() {
        rewriteRun(
          html(
            "<table><caption>Report<colgroup><col><tbody><tr><td>Data</table>",
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag table = doc.getRoot();
                assertThat(table.getChildren()).extracting(Xml.Tag::getName).containsExactly("caption", "colgroup", "tbody");
                assertThat(table.getChildren().get(1).getChildren()).extracting(Xml.Tag::getName).containsExactly("col");
                assertThat(table.getChildren().get(2).getChildren().get(0).getChildren())
                  .extracting(Xml.Tag::getName).containsExactly("td");
            })
          )
        );
    }

    @Test
    void scriptHoldsOneRunOfTextWhateverMarkupItSpells() {
        rewriteRun(
          html(
            """
              <html><head><script>
                document.write("<b>bold</b><!-- note --><![CDATA[x]]>");
                if (a <b) { x = "</p></style>"; }
              </script></head></html>
              """,
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag script = doc.getRoot().getChildren().get(0).getChildren().get(0);
                assertThat(script.getContent()).singleElement()
                  .isInstanceOfSatisfying(Xml.CharData.class, text -> assertThat(text.getText()).isEqualTo(
                    "document.write(\"<b>bold</b><!-- note --><![CDATA[x]]>\");\n" +
                    "  if (a <b) { x = \"</p></style>\"; }"));
            })
          )
        );
    }

    @Test
    void scriptAndStyleContentIsTextWhateverItHolds() {
        rewriteRun(
          html(
            """
              <html><head>
                <script>const s = '&amp;';</script>
                <script>const s = '&amp;'; a && b;</script>
                <style>a::after { content: "&lt;"; }</style>
              </head></html>
              """,
            spec -> spec.afterRecipe(doc -> {
                List<Xml.Tag> elements = doc.getRoot().getChildren().get(0).getChildren();
                assertThat(elements).extracting(t -> t.getValue().orElseThrow()).containsExactly(
                  "const s = '&amp;';", "const s = '&amp;'; a && b;", "a::after { content: \"&lt;\"; }");
            })
          )
        );
    }

    @Test
    void referencesInTitleAndTextareaStayReferences() {
        rewriteRun(
          html(
            "<html><head><title>a < b &amp; c</title></head><body><textarea>x &lt; y & z</textarea></body></html>",
            spec -> spec.afterRecipe(doc -> {
                Xml.Tag title = doc.getRoot().getChildren().get(0).getChildren().get(0);
                Xml.Tag textarea = doc.getRoot().getChildren().get(1).getChildren().get(0);
                assertThat(title.getContent()).extracting(c -> ((Xml.CharData) c).getText())
                  .containsExactly("a < b", "&amp;", "c");
                assertThat(textarea.getContent()).extracting(c -> ((Xml.CharData) c).getText())
                  .containsExactly("x", "&lt;", "y & z");
            })
          )
        );
    }

    @Test
    void fragmentOfSeveralElementsHasThemAllAsRoots() {
        rewriteRun(
          html(
            "<ul><li>one</ul>\n<p>two",
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).extracting(r -> ((Xml.Tag) r).getName()).containsExactly("ul", "p");
                assertThat(doc.getRoot().getName()).isEqualTo("ul");
            })
          )
        );
    }

    @Test
    void textBetweenAndAfterElementsIsInTheRoots() {
        rewriteRun(
          html(
            "Hello <b>dear</b> <i>world</i>!\n",
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.CharData.class,
                  Xml.Tag.class,
                  Xml.Tag.class,
                  Xml.CharData.class);
                assertThat(doc.getRoot().getName()).isEqualTo("b");
            })
          )
        );
    }

    @Test
    void textWithoutAnyElementIsARoot() {
        rewriteRun(
          html(
            "<!-- greeting -->\nHello\n",
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.Comment.class,
                  Xml.CharData.class);
                assertThat(((Xml.CharData) doc.getRoots().get(1)).getText()).isEqualTo("Hello");
                assertThat(doc.getRoot()).isNull();
            })
          )
        );
    }

    @Test
    void commentsAroundElementsAreRoots() {
        rewriteRun(
          html(
            "<!-- before -->\n<p>one</p>\n<!-- between -->\n<p>two</p>\n<!-- after -->\n",
            spec -> spec.afterRecipe(doc -> {
                assertThat(doc.getProlog().getMisc()).isEmpty();
                assertThat(doc.getRoots()).hasExactlyElementsOfTypes(
                  Xml.Comment.class,
                  Xml.Tag.class,
                  Xml.Comment.class,
                  Xml.Tag.class,
                  Xml.Comment.class);
                assertThat(doc.getEof()).isEmpty();
            })
          )
        );
    }

    @Test
    void textBeforeACommentAfterTheLastElement() {
        rewriteRun(
          html(
            "<p>one</p>text<!-- after -->"
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "<option{% if a == b %} selected=\"selected\"{% endif %}>x</option>",
      "<option{% if a == b\n   or c == d %}\n selected=\"selected\"{% endif %}>x</option>",
      "<p>\uD83D\uDE00</p><a href=\"{{ \"/feed.xml\" | prepend: site.url }}\">x</a>",
      "<option {{ if eq .Sex \"x\" }}selected{{ end }}>x</option>",
      "<option <?php if ($a == \"b\") { ?>selected<?php } ?>>x</option>",
      "<option <#if a == \"b\">selected</#if>>x</option>",
      "<option #if ($a == \"b\") selected #end>x</option>",
      "<a title=\"a > b\" href=\"{{ \"x\" }}\">x</a>",
      "<a class=\"<%= f(\"x\") %>\" href=\"{{ \"y\" }}\">x</a>",
      "<option <c:if test=\"${x}\">selected</c:if> value=\"{{ \"y\" }}\">x</option>",
      "<option ${a > b ? \"selected\" : \"\"} value=\"{{ \"y\" }}\">x</option>",
      "<div data-<?php echo \"x\" ?>=\"y\">z</div>",
    })
    void templateSyntaxInAMalformedStartTagMakesThePagePlainText(String source) {
        assertPlainText(parse("a.html", source), source);
    }

    @Test
    void twirlExpressionInAMalformedStartTagMakesThePagePlainText() {
        String source = "<link href=\"@routes.Assets.at(\"main.css\")\">";
        assertPlainText(parse("a.scala.html", source), source);
        assertThat(parse("a.html", source)).isInstanceOf(ParseError.class);
        assertThat(parse("a.scala.html", "<a @@click=\"go(\"x\")\">@y</a>")).isInstanceOf(ParseError.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "<p>{{ x }} <http://www.example.com/~a/> {{ y }}</p>",
      "<p title=\"say \"hi\" there\">{{ x }}</p>",
      "<p title=\"a>x</p><a href=\"{{ y }}\">z</a>",
      "<div \"x\"><a href=\"{{ \"y\" }}\">z</a></div>",
      "<p>x</p><div {{ \"x\" }}",
    })
    void templateSyntaxOutsideTheMalformedStartTagKeepsTheParseError(String source) {
        assertThat(parse("a.html", source)).isInstanceOf(ParseError.class);
    }

    @Test
    void endTagThatEndsNoOpenElementIsText() {
        rewriteRun(
          html(
            "<p>one</p>\n</div>\n\n<p>two</p> </b> three </i>\n",
            spec -> spec.afterRecipe(doc -> assertThat(doc.getRoots())
              .filteredOn(Xml.CharData.class::isInstance)
              .extracting(text -> ((Xml.CharData) text).getText())
              .containsExactly("</div>", "</b> three", "</i>"))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "<html><body><a href=x /></a></body></html>",
      "<div>one<br/></br/>two</div>",
      "<div>one<br></br>two</div>",
      "<div>one<br>two</br>three</div>",
      "</div></div>",
      "</div>&nbsp;</div>",
    })
    void endTagLeftOver(String source) {
        rewriteRun(
          html(source)
        );
    }

    @Test
    void commentsAndWhitespaceAfterTheRootAreAllowed() {
        rewriteRun(
          html(
            """
              <html></html>
              <!-- trailing -->
              """
          )
        );
    }

    @Test
    void endTagAddedToElementWhoseEndTagWasLeftOffIsPrinted() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new XmlIsoVisitor<>() {
              @Override
              public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                  Xml.Tag t = super.visitTag(tag, ctx);
                  if ("li".equals(t.getName()) && t.getClosing() == null) {
                      return t.withClosing(new Xml.Tag.Closing(Tree.randomId(), "", Markers.EMPTY, "li", ""));
                  }
                  return t;
              }
          })),
          html(
            "<ul><li>one<li>two</ul>",
            "<ul><li>one</li><li>two</li></ul>"
          )
        );
    }

    @Test
    void uppercaseTagNamesWithTurkishDefaultLocale() {
        Locale defaultLocale = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            rewriteRun(
              html(
                "<DIV><SCRIPT>go(\"</b>\");</SCRIPT><IMG src=\"a.png\"><UL><LI>one<LI>two</UL></DIV>",
                spec -> spec.afterRecipe(doc -> {
                    Xml.Tag div = doc.getRoot();
                    assertThat(div.getChildren()).extracting(Xml.Tag::getName).containsExactly("SCRIPT", "IMG", "UL");
                    assertThat(div.getChildren().get(2).getChildren()).extracting(Xml.Tag::getValue)
                      .containsExactly(Optional.of("one"), Optional.of("two"));
                })
              )
            );
        } finally {
            Locale.setDefault(defaultLocale);
        }
    }

    private static void assertPlainText(SourceFile parsed, String source) {
        assertThat(parsed).isInstanceOf(PlainText.class);
        assertThat(parsed.printAll()).isEqualTo(source);
        assertThat(parsed.getMarkers().findFirst(ParseExceptionResult.class).orElseThrow().getMessage())
          .contains("Malformed attribute in");
    }

    private void assertImpliedClose(Xml.Tag tag) {
        assertThat(tag.getMarkers().findFirst(HtmlImpliedClose.class)).isPresent();
        assertThat(tag.getClosing()).isNull();
    }

    static SourceFile parse(String path, String source) {
        return XmlParser.builder().build()
          .parseInputs(List.of(Input.fromString(Path.of(path), source)), null, new InMemoryExecutionContext(t -> {
          }))
          .findFirst().orElseThrow();
    }
}
