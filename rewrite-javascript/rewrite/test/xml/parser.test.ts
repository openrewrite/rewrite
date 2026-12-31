/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import {RecipeSpec} from "../../src/test";
import {getAttributeValue, getChildren, getRoot, getValue, isTag, unescapeXml, withAttributeValue, withName, withValue, xml, Xml, XmlParser} from "../../src/xml";
import {ParseErrorKind} from "../../src/parse-error";
import {TreePrinters} from "../../src/print";
import {SourceFile} from "../../src/tree";
import {randomId} from "../../src/uuid";

async function parse(text: string, sourcePath: string = "file.xml"): Promise<SourceFile> {
    return new XmlParser().parseOne({text, sourcePath});
}

async function parseDocument(text: string, sourcePath?: string): Promise<Xml.Document> {
    const sourceFile = await parse(text, sourcePath);
    expect(sourceFile.kind).toEqual(Xml.Kind.Document);
    return sourceFile as Xml.Document;
}

describe("XML parsing", () => {
    const spec = new RecipeSpec();

    test("xml declaration", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <?xml version="1.0" encoding="UTF-8" standalone="yes" ?>
              <root/>
            `
        )
    ));

    test("doctype with an internal subset", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <?xml version="1.0"?>
              <!DOCTYPE note SYSTEM "note.dtd" [
                  <!ELEMENT note (to,from,body)>
                  <!ATTLIST note id CDATA #REQUIRED>
                  <!ENTITY writer "Writer: &quot;Donald&quot; > Duck">
                  <!-- a comment in the subset -->
                  <?pi in subset?>
                  %parameterEntity;
              ]>
              <note id="1"><to>Tove</to><from>&writer;</from><body/></note>
            `
        )
    ));

    test("doctype with a public identifier", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.0 Strict//EN" 'http://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd' >
              <html/>
            `
        )
    ));

    test("lower case doctype", () => spec.rewriteRun(
        xml(`<!doctype html><html></html>`)
    ));

    test("comments", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <!-- before the root -->
              <root>
                  <!-- inside -->
                  <a/><!--adjacent--><!---->
              </root>
            `
        )
    ));

    test("processing instructions", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <?xml version="1.0"?>
              <?xml-stylesheet type="text/xsl" href="style.xsl"?>
              <?empty?>
              <?single ?>
              <?spaced   data with spaces   ?>
              <root>
                  <?php echo "hi"; ?>
              </root>
            `
        )
    ));

    test("CDATA", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <root>
                  <script><![CDATA[ if (a < b && c > d) { return "]]"; } ]]></script>
                  <![CDATA[]]>
                  text <![CDATA[<raw>]]> more text
              </root>
            `
        )
    ));

    test("entity and character references", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <root a="&lt;&amp;&#x41;&#65;">
                  &lt;tag&gt; &amp; &#169; &#xA9; &custom;
                  <b>x&amp;y</b>
              </root>
            `
        )
    ));

    test("attributes with single and double quotes and whitespace around =", () => spec.rewriteRun(
        xml(
            `<root a="1" b='2' c = "3"  d	=	'4'\n  e\n=\n"5" f='say "hi"' g="it's"   ></root>`
        )
    ));

    test("self-closing tags", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <root>
                  <a/>
                  <b />
                  <c attr="1"/>
                  <d attr="1"   />
                  <e></e>
              </root>
            `
        )
    ));

    test("closing tag with whitespace before >", () => spec.rewriteRun(
        xml(`<root><a></a  ></root >`)
    ));

    test("namespaces", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"
                             xmlns:m="https://www.example.org/stock" xmlns="urn:default">
                  <soap:Body>
                      <m:GetStockPrice m:currency="EUR">
                          <m:StockName>T</m:StockName>
                      </m:GetStockPrice>
                  </soap:Body>
              </soap:Envelope>
            `
        )
    ));

    test("mixed content", () => spec.rewriteRun(
        //language=xml
        xml(
            `
              <p>
                  Some <b>bold</b> and <i>italic</i> text, a <br/> break,
                  and   trailing   spaces
              </p>
            `
        )
    ));

    test("unicode names and text", () => spec.rewriteRun(
        xml(`<données clé="valeur">こんにちは 👋 <ü·x/></données>`)
    ));

    test("whitespace before the root and at the end of the file", () => spec.rewriteRun(
        xml(`\n\n  <root/>\n\n`)
    ));

    test("windows line endings", () => spec.rewriteRun(
        xml(`<?xml version="1.0"?>\r\n<root>\r\n  <a b="c"/>\r\n  text\r\n</root>\r\n`)
    ));

    test("JSP", () => spec.rewriteRun(
        {
            ...xml(
                `
                  <%@ page contentType="text/html" pageEncoding="UTF-8" %>
                  <%@taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core"%>
                  <html>
                      <%-- a JSP comment --%>
                      <%! int count = 0; %>
                      <% count++; %>
                      <p>Count: <%= count %></p>
                      <br>
                      <img src="a.png">
                  </html>
                `
            ),
            path: "index.jsp"
        }
    ));

    test("a JSP prolog keeps directives in order with the rest of the prolog", async () => {
        // given
        const source = [
            `<%@ page contentType="text/html" %>`,
            `<%-- Page layout --%>`,
            `<%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>`,
            `<% String title = "Home"; %>`,
            `<!DOCTYPE html>`,
            `<html><body><%@ include file="header.jspf" %><h1><%= title %></h1></body></html>`,
            ``
        ].join("\n");

        // when
        const jsp = await parseDocument(source, "home.jsp");

        // then
        expect(jsp.prolog.misc).toEqual([]);
        expect(jsp.roots.map(r => r.kind)).toEqual([
            Xml.Kind.JspDirective, Xml.Kind.JspComment, Xml.Kind.JspDirective, Xml.Kind.JspScriptlet,
            Xml.Kind.DocTypeDecl, Xml.Kind.Tag
        ]);
        expect(jsp.prolog.jspDirectives).toEqual([]);
        const body = getChildren(getRoot(jsp)!)[0];
        expect(body.content!.map(c => c.kind)).toContain(Xml.Kind.JspDirective);
        expect(await TreePrinters.print(jsp)).toEqual(source);
    });

    test("a scriptlet may start with a minus, which does not make it a JSP comment", async () => {
        // when
        const jsp = await parseDocument(`<p><%-- note --%><%-offset; %></p>`, "index.jsp");

        // then
        expect(getRoot(jsp)!.content!.map(c => c.kind)).toEqual([Xml.Kind.JspComment, Xml.Kind.JspScriptlet]);
        expect(await TreePrinters.print(jsp)).toEqual(`<p><%-- note --%><%-offset; %></p>`);
    });

    test("the markers of an HTML tree the Java parser built print the way the source was written", async () => {
        // given
        const document = await parseDocument(`<ul><li class="main">one</li><li>two</li><input disabled="true" name="a"/></ul>`);
        const marked = (x: Xml.Tag | Xml.Attribute | Xml.AttributeValue, kind: string) =>
            ({...x, markers: {...x.markers, markers: [...x.markers.markers, {kind, id: randomId()}]}});
        const [first, second, input] = getChildren(getRoot(document)!);
        const items = [first, second].map(li => ({...marked(li, Xml.MarkersKind.HtmlImpliedClose), closing: undefined}) as Xml.Tag);
        items[0] = {...items[0], attributes: [{...items[0].attributes[0],
            value: {...items[0].attributes[0].value, quote: "None"}}]};
        const unquoted = {...input.attributes[1], value: {...input.attributes[1].value, quote: "None"}} as Xml.Attribute;
        const boolean = marked(input.attributes[0], Xml.MarkersKind.ImplicitTrue) as Xml.Attribute;

        // when
        const printed = await TreePrinters.print({...document, roots: [{...getRoot(document)!,
            content: [...items, {...input, attributes: [boolean, unquoted]}]}]} as Xml.Document);

        // then
        expect(printed).toEqual(`<ul><li class=main>one<li>two<input disabled name=a/></ul>`);
    });

    test("a value that no longer fits the HTML way it was written is written the XML way", async () => {
        // given
        const document = await parseDocument(`<input disabled="true" class="main"/>`);
        const marked = (x: Xml.Attribute | Xml.AttributeValue, kind: string) =>
            ({...x, markers: {...x.markers, markers: [...x.markers.markers, {kind, id: randomId()}]}});
        const [disabled, cls] = getRoot(document)!.attributes;
        const input = {...getRoot(document)!, attributes: [
            marked(disabled, Xml.MarkersKind.ImplicitTrue) as Xml.Attribute,
            {...cls, value: {...cls.value, quote: "None"}} as Xml.Attribute
        ]};

        // when
        const changed = withAttributeValue(withAttributeValue(input, "disabled", "disabled"), "class", "main wide");

        // then
        expect(await TreePrinters.print({...document, roots: [changed]} as Xml.Document))
            .toEqual(`<input disabled="disabled" class="main wide"/>`);
    });

    test("a value given to an element whose end tag was left off keeps it left off", () => {
        // given
        const li: Xml.Tag = {
            kind: Xml.Kind.Tag, id: randomId(), prefix: "", name: "li", attributes: [], content: [],
            beforeTagDelimiterPrefix: "",
            markers: {kind: "org.openrewrite.marker.Markers", id: randomId(),
                markers: [{kind: Xml.MarkersKind.HtmlImpliedClose, id: randomId()}]}
        } as unknown as Xml.Tag;

        // when
        const changed = withValue(li, "one");

        // then
        expect(changed.closing).toBeUndefined();
    });

    test("renaming an element whose end tag was left off writes the end tag out", async () => {
        // given
        const document = await parseDocument(`<div><p>one</p></div>`);
        const p = getChildren(getRoot(document)!)[0];
        const implied = {...p, closing: undefined, markers: {...p.markers,
            markers: [{kind: Xml.MarkersKind.HtmlImpliedClose, id: randomId()}]}} as Xml.Tag;

        // when
        const renamed = withName(implied, "section");

        // then
        expect(await TreePrinters.print({...document, roots: [{...getRoot(document)!, content: [renamed]}]} as Xml.Document))
            .toEqual(`<div><section>one</section></div>`);
    });

    test("content after the root element of strict XML is a parse error", async () => {
        // when
        const sourceFile = await parse(`<a/>\ntrailing\n`);

        // then
        expect(sourceFile.kind).toEqual(ParseErrorKind);
    });

    test("a trailing Ctrl-Z is allowed", async () => {
        // when
        const document = await parseDocument(`<a/>\n\u001A`);

        // then
        expect(document.eof).toEqual(`\n\u001A`);
    });

    test("comments after the root element are allowed", async () => {
        // when
        const document = await parseDocument(`<a/>\n<!-- trailing -->\n`);

        // then
        expect(document.eof).toEqual(`\n<!-- trailing -->\n`);
    });

    test("a realistic UI5 view", () => spec.rewriteRun(
        {
            ...xml(
                //language=xml
                `
                  <mvc:View
                      controllerName="sap.ui.demo.walkthrough.controller.App"
                      xmlns="sap.m"
                      xmlns:core="sap.ui.core"
                      xmlns:mvc="sap.ui.core.mvc"
                      displayBlock="true">
                      <Shell>
                          <App class="myAppDemoWT">
                              <pages>
                                  <Page title="{i18n>homePageTitle}">
                                      <headerContent>
                                          <Button
                                              icon="sap-icon://hello-world"
                                              press=".onOpenDialog"/>
                                      </headerContent>
                                      <content>
                                          <!-- the panel -->
                                          <Panel headerText="{i18n>helloPanelTitle}" class="sapUiResponsiveMargin" width="auto">
                                              <content>
                                                  <Input value="{/recipient/name}" valueLiveUpdate="true" width="60%"/>
                                                  <Text text="Hello {/recipient/name}" class="sapUiSmallMargin"/>
                                                  <core:Fragment fragmentName="sap.ui.demo.walkthrough.view.HelloDialog" type="XML"/>
                                              </content>
                                          </Panel>
                                      </content>
                                  </Page>
                              </pages>
                          </App>
                      </Shell>
                  </mvc:View>
                `
            ),
            path: "webapp/view/App.view.xml"
        }
    ));

    test("byte order mark", async () => {
        // given
        const source = "\uFEFF<?xml version=\"1.0\"?>\n<root/>\n";

        // when
        const document = await parseDocument(source);

        // then
        expect(document.charsetBomMarked).toBe(true);
        expect(document.prolog.xmlDecl?.prefix).toEqual("");
        expect(await TreePrinters.print(document)).toEqual(source);
    });

    test("whitespace goes where the Java parser puts it", async () => {
        // given
        const source = `  <?xml version="1.0"?>\n<!-- c -->\n<root a = "1"  >\n  text\n  <b/>\n  &amp; more \n</root>\n`;

        // when
        const document = await parseDocument(source);

        // then
        expect(document.prefix).toEqual("  ");
        expect(document.prolog.misc[0].prefix).toEqual("\n");
        const root = getRoot(document)!;
        expect(root.prefix).toEqual("\n");
        expect(root.attributes[0]).toMatchObject({prefix: " ", beforeEquals: " ", value: {prefix: " ", value: "1"}});
        expect(root.beforeTagDelimiterPrefix).toEqual("  ");
        expect(root.content!.map(c => [c.kind, c.prefix, (c as Xml.CharData).text, (c as Xml.CharData).afterText]))
            .toEqual([
                [Xml.Kind.CharData, "\n  ", "text", "\n  "],
                [Xml.Kind.Tag, "", undefined, undefined],
                [Xml.Kind.CharData, "\n  ", "&amp;", ""],
                [Xml.Kind.CharData, " ", "more", " \n"],
            ]);
        expect(root.closing!.prefix).toEqual("");
        expect(document.eof).toEqual("\n");
    });

    test("self-closing tag has no content while an empty one does", async () => {
        // when
        const document = await parseDocument(`<root><a/><b></b></root>`);

        // then
        const [a, b] = getChildren(getRoot(document)!);
        expect(a.content).toBeUndefined();
        expect(a.closing).toBeUndefined();
        expect(b.content).toEqual([]);
        expect(b.closing?.name).toEqual("b");
    });

    test("tag helpers", async () => {
        // when
        const document = await parseDocument(`<root a="x&amp;y"><v>1&lt;2</v><v/><w>t</w></root>`);

        // then
        expect(getAttributeValue(getRoot(document)!, "a")).toEqual("x&amp;y");
        expect(getChildren(getRoot(document)!, "v")).toHaveLength(2);
        expect(getValue(getChildren(getRoot(document)!, "v")[0])).toEqual("1<2");
        expect(getValue(getChildren(getRoot(document)!, "w")[0])).toEqual("t");
        expect(getRoot(document)!.content!.every(isTag)).toBe(true);
    });

    test("tag value keeps the whitespace around entities", async () => {
        // when
        const document = await parseDocument(`<root><v>Orders &amp; Returns</v><v> 1 &lt; 2 &gt; 0 </v><v>&lt; &gt;</v><v>&amp;</v><v><![CDATA[&lt;]]></v><v><![CDATA[&lt;]]> x</v></root>`);

        // then
        expect(getChildren(getRoot(document)!, "v").map(getValue)).toEqual(["Orders & Returns", "1 < 2 > 0", "< >", "&", "&lt;", "&lt; x"]);
    });

    test("HTML void elements only in HTML-like files", async () => {
        // when
        const jsp = await parseDocument(`<p><br></p>`, "index.jsp");
        const notJsp = await parse(`<p><br></p>`, "index.xml");

        // then
        const br = getChildren(getRoot(jsp)!)[0];
        expect(br.markers.markers.map(m => m.kind)).toEqual([Xml.MarkersKind.HtmlVoidElement]);
        expect(await TreePrinters.print(jsp)).toEqual(`<p><br></p>`);
        expect(notJsp.kind).toEqual(ParseErrorKind);
    });

    test("tag file is parsed as HTML", async () => {
        // when
        const tag = await parseDocument(`<%@ tag body-content="scriptless" %>
<label><input type="text"><jsp:doBody/></label>
`, "WEB-INF/tags/field.tag");

        // then
        expect(tag.roots.map(r => r.kind)).toEqual([Xml.Kind.JspDirective, Xml.Kind.Tag]);
        const input = getChildren(getRoot(tag)!)[0];
        expect(input.markers.markers.map(m => m.kind)).toEqual([Xml.MarkersKind.HtmlVoidElement]);
    });

    test("frame is an HTML void element", async () => {
        // given
        const source = `<html>\n  <frameset cols="20%,80%">\n    <frame src="menu.jsp">\n    <frame src="content.jsp">\n  </frameset>\n</html>`;

        // when
        const jsp = await parseDocument(source, "frames.jsp");
        const html = await parseDocument(source, "frames.html");
        const notHtml = await parse(source, "frames.xml");

        // then
        for (const document of [jsp, html]) {
            const frames = getChildren(getChildren(getRoot(document)!)[0]);
            expect(frames.map(f => f.name)).toEqual(["frame", "frame"]);
            expect(frames.map(f => f.markers.markers.map(m => m.kind)))
                .toEqual([[Xml.MarkersKind.HtmlVoidElement], [Xml.MarkersKind.HtmlVoidElement]]);
            expect(await TreePrinters.print(document)).toEqual(source);
        }
        expect(notHtml.kind).toEqual(ParseErrorKind);
    });

    test("a value given to an HTML void element prints", async () => {
        // given
        const jsp = await parseDocument(`<p><br></p>`, "index.jsp");

        // when
        const br = withValue(getChildren(getRoot(jsp)!)[0], "x");

        // then
        expect(await TreePrinters.print({...jsp, roots: [{...getRoot(jsp)!, content: [br]}]} as Xml.Document))
            .toEqual(`<p><br>x</br></p>`);
    });

    test("a character reference beyond Unicode stays as written", () => {
        expect(unescapeXml("a&#x110000;b&#169;")).toEqual("a&#x110000;b©");
    });

    test("a document without a root element puts the whitespace where the Java parser does", async () => {
        // given
        const sources = [``, `   \n`, `<!-- c -->\n`, `  <?xml version="1.0"?>  \n  <!-- c -->\n\n`];

        // when
        const documents = await Promise.all(sources.map(s => parseDocument(s)));

        // then
        expect(documents.map(d => [d.roots, d.prefix, d.prolog.misc.map(m => m.prefix), d.eof])).toEqual([
            [[], "", [], ""],
            [[], "   \n", [], ""],
            [[], "", [""], "\n"],
            [[], "  ", ["  \n  "], "\n\n"],
        ]);
        expect(await Promise.all(documents.map(d => TreePrinters.print(d)))).toEqual(sources);
    });

    test("a JSP file without HTML", () => spec.rewriteRun(
        {
            //language=html
            ...xml(
                `
                  <%-- This is a JSP comment that won't appear in the HTML output --%>
                `
            ),
            path: "noHtmlContent.jsp"
        }
    ));

    test.each([
        ["an unclosed element", `<root><a></root>`],
        ["a mismatched closing tag", `<root></toor>`],
        ["an unquoted attribute value", `<root a=1/>`],
        ["a '<' in an attribute value", `<root a="<"/>`],
        ["an attribute without a value", `<root a/>`],
        ["an invalid reference", `<root>& </root>`],
        ["text without a root element", `<!-- c -->text`],
    ])("reports %s as a parse error", async (_, source) => {
        // when
        const sourceFile = await parse(source);

        // then
        expect(sourceFile.kind).toEqual(ParseErrorKind);
    });

    test("accepts the paths the Java parser accepts", () => {
        expect(XmlParser.accept("pom.xml")).toBe(true);
        expect(XmlParser.accept("webapp/view/App.view.xml")).toBe(true);
        expect(XmlParser.accept("schema.XSD")).toBe(true);
        expect(XmlParser.accept("src/App.csproj")).toBe(true);
        expect(XmlParser.accept("Web.Release.config")).toBe(true);
        expect(XmlParser.accept("nuget.config")).toBe(true);
        expect(XmlParser.accept("src/main/webapp/.wmproject.properties")).toBe(true);
        expect(XmlParser.accept("WEB-INF/tags/layout.tag")).toBe(true);
        expect(XmlParser.accept("application.properties")).toBe(false);
        expect(XmlParser.accept("src/app/a.component.html")).toBe(true);
        expect(XmlParser.accept("INDEX.HTM")).toBe(true);
        expect(XmlParser.accept("WEB-INF/header.jspf")).toBe(true);
        expect(XmlParser.accept("other.config")).toBe(false);
        expect(XmlParser.accept(".xml")).toBe(false);
    });
});

describe("HTML parsing", () => {

    async function parseHtml(text: string, sourcePath: string = "a.component.html"): Promise<Xml.Document> {
        const document = await parseDocument(text, sourcePath);
        expect(await TreePrinters.print(document)).toEqual(text);
        return document;
    }

    function kindsAndText(content: Xml.Content[] | undefined): string[] {
        return content!.map(c => c.kind === Xml.Kind.CharData ? c.text : isTag(c) ? `<${c.name}>` : c.kind);
    }

    test("Angular attribute names", async () => {
        const names = ["[input]", "(output)", "[(ngModel)]", "*ngIf", "[@slide]", "@click", ":prop", "[class.a-b]"];
        const document = await parseHtml(`<my-comp ${names.map(n => `${n}="x"`).join(" ")} #ref></my-comp>`);
        expect(getRoot(document)!.attributes.map(a => a.key.name)).toEqual([...names, "#ref"]);
    });

    test("attributes without a value read as true", async () => {
        const document = await parseHtml(`<input  disabled   name="q" readonly/>`);
        expect(getRoot(document)!.attributes).toMatchObject([
            {prefix: "  ", key: {name: "disabled"}, beforeEquals: "", value: {quote: "Double", value: "true"},
                markers: {markers: [{kind: Xml.MarkersKind.ImplicitTrue}]}},
            {prefix: "   ", key: {name: "name"}, value: {value: "q"}, markers: {markers: []}},
            {prefix: " ", key: {name: "readonly"}, markers: {markers: [{kind: Xml.MarkersKind.ImplicitTrue}]}}
        ]);
    });

    test("unquoted attribute values", async () => {
        const document = await parseHtml(`<a class=main id = x-1 href=/a/b?c=d&e=f/>link</a>`);
        expect(getRoot(document)!.attributes.map(a => [a.value.quote, a.value.value]))
            .toEqual([["None", "main"], ["None", "x-1"], ["None", "/a/b?c=d&e=f/"]]);
    });

    test("less than and ampersands in attribute values", async () => {
        const document = await parseHtml(`<p *ngIf="a < b && c" title='x < y'></p>`);
        expect(getRoot(document)!.attributes.map(a => a.value.value)).toEqual(["a < b && c", "x < y"]);
    });

    test("all top-level content is in the roots", async () => {
        const document = await parseHtml(`<!-- c -->\nHello <b>dear</b>\n<i>world</i>!\n`);
        expect(kindsAndText(document.roots)).toEqual([Xml.Kind.Comment, "Hello", "<b>", "<i>", "!"]);
        expect(document.roots[3].prefix).toEqual("\n");
        expect(document.eof).toEqual("");
        expect(document.prolog.misc).toEqual([]);
    });

    test("several top-level elements of a JSP fragment", async () => {
        const document = await parseHtml(`<div>a</div>\n<div>b</div>\n`, "fragment.jspf");
        expect(kindsAndText(document.roots)).toEqual(["<div>", "<div>"]);
        expect(document.eof).toEqual("\n");
    });

    test("control flow blocks are text around the elements in them", async () => {
        const document = await parseHtml(`@if (a < b) {\n  <p>x</p>\n} @else {\n  y\n}\n@let z = a && b;\n`);
        expect(kindsAndText(document.roots))
            .toEqual(["@if (a", "< b) {", "<p>", "} @else {\n  y\n}\n@let z = a", "&", "& b;"]);
    });

    test("less than and ampersands that begin no markup are text", async () => {
        const document = await parseHtml(`<p>x <- y, 1 <2 &amp; Tom & Jerry &copy 1 </3 <!foo> &×;</p>`);
        expect(kindsAndText(getRoot(document)!.content))
            .toEqual(["x", "<- y, 1", "<2", "&amp;", "Tom", "& Jerry", "&copy 1", "</3", "<!foo>", "&", "×;"]);
    });

    test.each(["script", "style", "SCRIPT"])("the content of %s is text up to its end tag", async name => {
        const text = `if (a<b && c > d) { x = "</p><!-- n -->&amp;<%= y %>"; }`;
        const document = await parseHtml(`<${name}>\n${text}\n</${name}>`);
        expect(getRoot(document)!.content).toMatchObject([{prefix: "\n", text, afterText: "\n"}]);
    });

    test.each(["title", "textarea"])("the content of %s is text and references", async name => {
        const document = await parseHtml(`<${name}>a <b> &lt; c & d</${name}>`);
        expect(kindsAndText(getRoot(document)!.content)).toEqual(["a <b>", "&lt;", "c & d"]);
    });

    test("elements whose end tag was left off", async () => {
        const document = await parseHtml(`<ul>\n  <li>a\n  <li><p>b\n</ul>\n<p>c\n<div>d</div>\n<p>e\n`);

        const ul = getRoot(document)!;
        expect(kindsAndText(document.roots)).toEqual(["<ul>", "<p>", "<div>", "<p>"]);
        expect(getChildren(ul)).toMatchObject([
            {prefix: "\n  ", closing: undefined, content: [{text: "a", afterText: ""}],
                markers: {markers: [{kind: Xml.MarkersKind.HtmlImpliedClose}]}},
            {prefix: "\n  ", closing: undefined, content: [{name: "p", content: [{text: "b", afterText: ""}]}]}
        ]);
        expect(ul.closing!.prefix).toEqual("\n");
        expect(document.roots.map(r => r.prefix)).toEqual(["", "\n", "\n", "\n"]);
        expect(document.eof).toEqual("\n");
    });

    test("a nested list stays inside its list item", async () => {
        const document = await parseHtml(`<ul><li>a<ul><li>b</ul><li>c</ul>`);
        const items = getChildren(getRoot(document)!);
        expect(items.map(i => i.name)).toEqual(["li", "li"]);
        expect(getChildren(items[0]).map(i => i.name)).toEqual(["ul"]);
    });

    test("table parts whose end tags were left off are siblings", async () => {
        const document = await parseHtml(`<table><caption>R<colgroup><col><tbody><tr><td>1<td>2<tr><td>3</table>`);
        const [caption, colgroup, tbody] = getChildren(getRoot(document)!);
        expect([caption, colgroup, tbody].map(t => t.name)).toEqual(["caption", "colgroup", "tbody"]);
        expect(getChildren(tbody).map(tr => getChildren(tr).length)).toEqual([2, 1]);
    });

    test("a void element with its own end tag", async () => {
        const document = await parseHtml(`<p><br></br><br></p>`);
        const [closed, unclosed] = getChildren(getRoot(document)!);
        expect(closed.closing!.name).toEqual("br");
        expect(unclosed.markers.markers.map(m => m.kind)).toEqual([Xml.MarkersKind.HtmlVoidElement]);
    });

    test("a misnested end tag ends the element it names", async () => {
        const document = await parseHtml(`<div><b><i>x</b></i></div>`);
        const [b] = getChildren(getRoot(document)!);
        expect(b.closing!.name).toEqual("b");
        expect(getChildren(b)).toMatchObject([
            {name: "i", closing: undefined, markers: {markers: [{kind: Xml.MarkersKind.HtmlImpliedClose}]}}
        ]);
        expect(kindsAndText(getRoot(document)!.content)).toEqual(["<b>", "</i>"]);
    });

    test("an unclosed element ends with the element it is in", async () => {
        const document = await parseHtml(`<table><tr><td><label><details>x</label></td></tr></table><div><script>y`);
        const [label] = getChildren(getChildren(getChildren(getRoot(document)!)[0])[0]);
        expect(label.closing!.name).toEqual("label");
        expect(getChildren(label)).toMatchObject([{name: "details", closing: undefined}]);
        expect(kindsAndText(document.roots)).toEqual(["<table>", "<div>"]);
    });

    test("an end tag in a table does not end an element around the table", async () => {
        const document = await parseHtml(`<div><table><tr><td>x</div></td></tr></table><p>y</p></div>`);
        expect(getChildren(getRoot(document)!).map(t => t.name)).toEqual(["table", "p"]);
    });

    test("an end tag that ends no open element is text", async () => {
        const document = await parseHtml(`<p>one</p>\n</div>\n\n<p>two</p> </b> three </i>\n`);
        expect(kindsAndText(document.roots)).toEqual(["<p>", "</div>", "<p>", "</b> three", "</i>"]);
    });

    test("renaming an unclosed element leaves it unclosed", async () => {
        const document = await parseHtml(`<body><div>x</body>`);
        expect(withName(getChildren(getRoot(document)!)[0], "main").closing).toBeUndefined();
    });

    test("elements paired across conditional blocks", async () => {
        const document = await parseHtml(
            `<div><c:if test="\${x}"><div></c:if><p>y</p><c:if test="\${x}"></div></c:if></div>`);
        expect(getChildren(getRoot(document)!).map(t => [t.name, t.closing!.name]))
            .toEqual([["c:if", "c:if"], ["p", "p"], ["c:if", "c:if"]]);
    });

    test.each([
        [`value="1" <c:if test="\${a > 'b'}">selected="selected"</c:if>`,
            ["value", `<c:if test="\${a > 'b'}">`, "selected", "</c:if>"]],
        [`<% if (a > b) { %>selected<% } %>`, ["<% if (a > b) { %>", "selected", "<% } %>"]],
        [`<%= a > b ? "selected" : "" %> class="c"`, [`<%= a > b ? "selected" : "" %>`, "class"]],
        [`\${a eq "b" ? 'selected="selected"' : ''}`, [`\${a eq "b" ? 'selected="selected"' : ''}`]],
        [`<%-- a > b --%> data-<%= name %>="x" \${attributes}`,
            ["<%-- a > b --%>", "data-<%= name %>", "\${attributes}"]]
    ])("JSP between attributes in <option %s>", async (attributes, names) => {
        const document = await parseHtml(`<option ${attributes}>x</option>`);
        expect(getRoot(document)!.attributes.map(a => a.key.name)).toEqual(names);
    });

    test.each([
        `"<%= request.getAttribute("id") %>"`,
        `"\${fn:replace(id, "a", '}')}"`,
        `"<c:url value="/x"/>"`,
        `"<c:if test="\${x > "1"}">y</c:if>"`,
        `'<c:out value='\${x}'/>'`,
        `<%= request.getAttribute("id") %>`,
        `\${x eq "y z"}`,
        `"a \${ b"`,
        `"a <% b"`,
        `"a <c:d b"`,
        `"C:\\"`
    ])("quotes of JSP in the attribute value %s", async value => {
        const document = await parseHtml(`<a href=${value} class="b">x</a>`);
        expect(getRoot(document)!.attributes.map(a => [a.key.name, a.value.value]))
            .toEqual([["href", value.replace(/^(["'])(.*)\1$/, "$2")], ["class", "b"]]);
    });

    test("escaped quotes in a custom tag attribute", async () => {
        const document = await parseHtml(`<c:set var="x" value="selected=\\"selected\\""/>`);
        expect(getAttributeValue(getRoot(document)!, "value")).toEqual(`selected=\\"selected\\"`);
    });

    test("an XML declaration after a directive", async () => {
        const document = await parseHtml(`<%@ page session="false" %>\n<?xml version="1.0"?>\n<html></html>`);
        expect(document.roots.map(r => r.kind))
            .toEqual([Xml.Kind.JspDirective, Xml.Kind.ProcessingInstruction, Xml.Kind.Tag]);
    });

    test("markup that does not end makes the page plain text", async () => {
        const source = `<p>a</p><!-- unterminated`;
        const sourceFile = await parse(source, "a.html");
        expect(sourceFile.kind).toEqual("org.openrewrite.text.PlainText");
        expect(await TreePrinters.print(sourceFile)).toEqual(source);
        const failure = sourceFile.markers.markers.find(m => m.kind === "org.openrewrite.ParseExceptionResult") as any;
        expect(failure?.parserType).toEqual("XmlParser");
        expect(failure?.message).toContain("Markup that closes no open element at line");
    });

    async function expectPlainText(source: string, sourcePath: string): Promise<void> {
        const sourceFile = await parse(source, sourcePath);
        expect(sourceFile.kind).toEqual("org.openrewrite.text.PlainText");
        expect(await TreePrinters.print(sourceFile)).toEqual(source);
        const failure = sourceFile.markers.markers.find(m => m.kind === "org.openrewrite.ParseExceptionResult") as any;
        expect(failure?.message).toMatch(/Expected ('>'|a value for attribute \S+) at line/);
    }

    test.each([
        `<option{% if a == b %} selected="selected"{% endif %}>x</option>`,
        `<option{% if a == b\n   or c == d %}\n selected="selected"{% endif %}>x</option>`,
        `<p>\u{1F600}</p><a href="{{ "/feed.xml" | prepend: site.url }}">x</a>`,
        `<option {{ if eq .Sex "x" }}selected{{ end }}>x</option>`,
        `<option <?php if ($a == "b") { ?>selected<?php } ?>>x</option>`,
        `<option <#if a == "b">selected</#if>>x</option>`,
        `<option #if ($a == "b") selected #end>x</option>`,
        `<a title="a > b" href="{{ "x" }}">x</a>`,
        `<a class="<%= f("x") %>" href="{{ "y" }}">x</a>`,
        `<option <c:if test="\${x}">selected</c:if> value="{{ "y" }}">x</option>`,
        `<option \${a > b ? "selected" : ""} value="{{ "y" }}">x</option>`,
        `<div data-<?php echo "x" ?>="y">z</div>`
    ])("template syntax in the malformed start tag of %j makes the page plain text", async source => {
        await expectPlainText(source, "a.html");
    });

    test("a Twirl expression in a malformed start tag makes the page plain text", async () => {
        const source = `<link href="@routes.Assets.at("main.css")">`;
        await expectPlainText(source, "a.scala.html");
        expect((await parse(source, "a.html")).kind).toEqual(ParseErrorKind);
        expect((await parse(`<a @@click="go("x")">@y</a>`, "a.scala.html")).kind).toEqual(ParseErrorKind);
    });

    test.each([
        [`<a b= >x</a>`, "Expected a value for attribute b"],
        // Template syntax outside the start tag that fails
        [`<p>{{ x }} <http://www.example.com/~a/> {{ y }}</p>`, "Expected '>'"],
        [`<p title="say "hi" there">{{ x }}</p>`, "Expected '>'"],
        [`<p title="a>x</p><a href="{{ y }}">z</a>`, "Expected '>'"],
        [`<div "x"><a href="{{ "y" }}">z</a></div>`, "Expected '>'"],
        [`<p>x</p><div {{ "x" }}`, "Expected '>'"],
        [`<a "b">x</a>`, "Expected '>'"],
        [`<a b="c>x</a>`, "Malformed value of attribute b"]
    ])("reports %j as a parse error", async (source, message) => {
        const sourceFile = await parse(source, "a.html");
        expect(sourceFile.kind).toEqual(ParseErrorKind);
        expect((sourceFile.markers.markers[0] as any).message).toContain(message);
    });
});
