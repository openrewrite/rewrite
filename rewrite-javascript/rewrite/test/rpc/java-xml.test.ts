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
import {describeJavaRpc, testJavaRpc} from "../../src/test/java-rpc.mjs";
import {RecipeSpec} from "../../src/test";
import {prepareJavaRecipe} from "../../src/rpc";
import {ExecutionContext} from "../../src/execution";
import {ParseErrorKind} from "../../src/parse-error";
import {TreePrinters} from "../../src/print";
import {getRoot, isTag, withAttributeValue, xml, Xml, XmlParser, XmlVisitor} from "../../src/xml";

/**
 * Sources whose trees the Java and TypeScript parsers have to agree on, down to where each run of whitespace goes.
 */
const samples: { [name: string]: { text: string, sourcePath?: string } } = {
    "declaration and doctype": {
        text: `<?xml version="1.0" encoding="UTF-8" standalone='yes' ?>\n` +
            `<!DOCTYPE note SYSTEM "note.dtd" [\n  <!ELEMENT note (to)>\n  <!ENTITY w "a > b">\n  <!-- c -->\n  %pe;\n]>\n` +
            `<note/>\n`
    },
    "doctype with public id": {
        text: `<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.0 Strict//EN" 'http://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd' >\n<html></html>`
    },
    "comments and processing instructions": {
        text: `  <!-- first -->\n<?xml-stylesheet href="a.xsl"?>\n<?empty?>\n<?single ?>\n<?spaced   data  ?>\n` +
            `<root><!--in--><?php echo 1; ?>\n  <!---->\n</root>\n<!-- trailing -->\n`
    },
    "attributes": {
        text: `<root a="1" b='2' c = "3"  d\t=\t'4'\n  e\n=\n"5" f='say "hi"' g="it's"   ><a x="1"/><b  /></root  >`
    },
    "mixed content and references": {
        text: `<p>\n  Some <b>bold</b>, &lt;tag&gt; &amp; &#169;&#xA9; text \n  <![CDATA[ <raw> ]]> tail  \n</p>\n`
    },
    "namespaces": {
        text: `<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/" xmlns="urn:d">\n` +
            `  <soap:Body><m:Get xmlns:m="urn:m" m:c="EUR"/></soap:Body>\n</soap:Envelope>`
    },
    "windows line endings": {
        text: `<?xml version="1.0"?>\r\n<root>\r\n  <a b="c"/>\r\n  text\r\n</root>\r\n`
    },
    "byte order mark": {
        text: `\uFEFF<?xml version="1.0"?>\n<root/>\n`
    },
    "JSP": {
        text: `<%@ page contentType="text/html" %>\n<%@taglib prefix="c" uri="u"%>\n<html>\n  <%-- c --%>\n  <%! int i = 0; %>\n` +
            `  <% i++; %>\n  <p>Count: <%= i %></p>\n  <br>\n  <img src="a.png">\n</html>\n`,
        sourcePath: "index.jsp"
    },
    "UI5 view": {
        text: `<mvc:View\n    controllerName="sap.ui.demo.walkthrough.controller.App"\n    xmlns="sap.m"\n` +
            `    xmlns:mvc="sap.ui.core.mvc"\n    displayBlock="true">\n  <Shell>\n    <App class="myAppDemoWT">\n` +
            `      <Page title="{i18n>homePageTitle}">\n        <Button icon="sap-icon://hello-world" press=".onOpenDialog"/>\n` +
            `      </Page>\n    </App>\n  </Shell>\n</mvc:View>\n`,
        sourcePath: "webapp/view/App.view.xml"
    },
    "an empty file": {
        text: ``
    },
    "a file of whitespace": {
        text: `   \n`
    },
    "a prolog without a root element": {
        text: `  <?xml version="1.0"?>  \n  <!-- c -->\n\n`
    },
    "a JSP directive without a root element": {
        text: `<%@ page x="1" %>\n`,
        sourcePath: "index.jsp"
    },
};

/**
 * HTML both parsers read as an `Xml.Document`, all of which strict XML rejects or reads differently.
 */
const htmlSamples: { [name: string]: string } = {
    "Angular bindings": `<my-c [in]="a" (out)="b()" [(ngModel)]="m" *ngIf="a < b && c" #ref [@slide]="s" @click="x" :p='y'>\n  {{ a }}\n</my-c>\n`,
    "attributes without a value or quotes": `<input  disabled   name=q value = a/b?c=d&e readonly/><input checked\n>\n<a b='x'c="y" d=e"f>g</a>`,
    "several top-level elements": `\n<!-- c -->\n<p>a</p>\n\n<p>b</p> text\n<br>\n`,
    "text only": `  {{ title }}\n`,
    "an empty template": ``,
    "a template of whitespace": ` \n `,
    "control flow blocks": `@if (a < b) {\n  <p>x</p>\n} @else {\n  y\n}\n@for (i of is; track i.id) { <li>{{ i }}</li> }\n@let z = a && b;\n`,
    "ICU expressions": `{n, plural, =0 {none} =1 {<b>one</b>} other {many}}`,
    "stray delimiters": `<p>x <- y, 1 <2 & more &amp; &copy 1 </3 <!foo> <é &×; <? z</p>\n < x`,
    "raw text": `<script>\n  if (a<b && c) x = "</p>&amp;<%= y %>";\n</script><style>a > b</style><script></script><script>\n</script>`,
    "title and textarea": `<title>a <b> &lt; c & d &×; e</title><textarea>  </textarea>`,
    "a page without optional end tags": `<!doctype html>\n<html lang=en>\n<head>\n  <title>t</title>\n<body>\n<p>a\n<p>b \n<div>c</div>\n<ul>\n  <li>d\n  <li><p>e\n</ul>\n`,
    "a table without optional end tags": `<table><caption>R<colgroup><col><thead><tr><th>a<tbody>\n<tr><td>1<td>2\n<tr><td>3\n</table>`,
    "other lists without optional end tags": `<dl><dt>t<dd>d<dt>u<dd>e</dl><select><optgroup><option>a<option selected>b<optgroup></select>`,
    "a nested list": `<UL><li>a<ul><LI>b</ul><li>c</UL>`,
    "void elements": `<p>a<br>b<br/>c<br></br>d<IMG src=x></p>`,
    "misnested tags": `<div><b><i>x</b></i></div>`,
    "supplementary characters": `<p 👋=👋>👋 <b>👋</b>\n<p>👋\n`,
    "JSP elements": `<%@ page session %>\n<% if (x) { %><a href="<%= y %>"><% } %>z</a>\n<%-- c --%>`,
    "an unclosed element": `<div>`,
    "unclosed elements in a closed one": `<div><span></div>\n<div><b>a<i>b</div> c`,
    "an end tag without a start tag": `<p>a</p></div>`,
    "an end tag after a self-closing tag": `<html><body><a href=x /></a></body></html>`,
    "elements opened and closed in different blocks": `<c:if test="\${w}"><div class="wide"></c:if>\n<table><tr><td>a</div></table>\n<c:if test="\${w}"></div></c:if>`,
    "JSP inside a start tag": `<a <% x %>>y</a>\n<input value="<%= p("q") %>" <c:if test="\${r}">readonly</c:if> \${attrs}>`,
};

/**
 * HTML neither parser reads as an `Xml.Document`, by what they give for it instead.
 */
const unparseableHtml: [string, string][] = [
    ["org.openrewrite.text.PlainText", `<p>a</p><!-- unterminated`],
    [ParseErrorKind, `<a b= >x</a>`],
];

/**
 * A tree without what differs between two parses of the same source: ids, and absent values that one side
 * holds as `undefined` and the other as `null`.
 */
function shape(tree: any): any {
    if (Array.isArray(tree)) {
        return tree.map(shape);
    } else if (tree !== null && typeof tree === "object") {
        const result: any = {};
        for (const [key, value] of Object.entries(tree)) {
            if (key !== "id" && value !== null && value !== undefined) {
                result[key] = shape(value);
            }
        }
        return result;
    }
    return tree;
}

function syntax(document: Xml.Document): any {
    return shape({prefix: document.prefix, prolog: document.prolog, roots: document.roots, eof: document.eof});
}

describeJavaRpc("XML across the Java RPC boundary", () => {

    const allSamples = [
        ...Object.entries(samples),
        ...Object.entries(htmlSamples).flatMap(([name, text]) => [
            [`${name} in HTML`, {text, sourcePath: "a.component.html"}],
            [`${name} in a JSP fragment`, {text, sourcePath: "a.jspf"}]
        ] as [string, { text: string, sourcePath: string }][])
    ];
    for (const [name, {text, sourcePath = "file.xml"}] of allSamples) {
        testJavaRpc(`Java and TypeScript parse ${name} into the same tree`, async ({javaRpc}) => {
            // when
            const [fromJava] = await javaRpc.rpc.parse([{text, sourcePath}], Xml.Kind.Document);
            const fromTypeScript = await new XmlParser().parseOne({text, sourcePath});

            // then
            expect(fromJava.kind).toEqual(Xml.Kind.Document);
            expect(fromTypeScript.kind).toEqual(Xml.Kind.Document);
            expect(syntax(fromTypeScript as Xml.Document)).toEqual(syntax(fromJava as Xml.Document));
            expect((fromTypeScript as Xml.Document).charsetBomMarked).toEqual((fromJava as Xml.Document).charsetBomMarked);
            expect(await TreePrinters.print(fromJava)).toEqual(text);
            expect(await javaRpc.rpc.print(fromTypeScript)).toEqual(text);
        });
    }

    for (const [kind, text] of unparseableHtml) {
        testJavaRpc(`neither Java nor TypeScript parses ${text} as markup`, async ({javaRpc}) => {
            // when
            const [fromJava] = await javaRpc.rpc.parse([{text, sourcePath: "a.html"}], Xml.Kind.Document);
            const fromTypeScript = await new XmlParser().parseOne({text, sourcePath: "a.html"});

            // then
            expect(fromJava.kind).toEqual(kind);
            expect(fromTypeScript.kind).toEqual(kind);
        });
    }

    testJavaRpc("a TypeScript recipe edits a document the Java parser produced", async ({javaRpc}) => {
        // given
        const text = samples["UI5 view"].text;
        const [fromJava] = await javaRpc.rpc.parse([{text, sourcePath: "webapp/view/App.view.xml"}], Xml.Kind.Document);
        const visitor = new class extends XmlVisitor<ExecutionContext> {
            protected async visitAttribute(attribute: Xml.Attribute, p: ExecutionContext): Promise<Xml | undefined> {
                const a = await super.visitAttribute(attribute, p) as Xml.Attribute;
                const changed: Xml.Attribute = {...a, value: {...a.value, value: "my.app.Home"}};
                return a.key.name === "controllerName" ? changed : a;
            }
        };

        // when
        const after = await visitor.visit<Xml.Document>(fromJava, new ExecutionContext());

        // then
        expect(after).not.toBe(fromJava);
        expect(await javaRpc.rpc.print(after!)).toEqual(text.replace("sap.ui.demo.walkthrough.controller.App", "my.app.Home"));
    });

    testJavaRpc("a TypeScript recipe edits one of several top-level elements of a JSP the Java parser produced", async ({javaRpc}) => {
        // given
        const text = `<%@ page contentType="text/html" %>\n<jsp:useBean id="branch" class="x.Branch" scope="request"/>\n` +
            `<html>\n  <body>x</body>\n</html>\n`;
        const [fromJava] = await javaRpc.rpc.parse([{text, sourcePath: "branch.jsp"}], Xml.Kind.Document);
        const document = fromJava as Xml.Document;
        const visitor = new class extends XmlVisitor<ExecutionContext> {
            protected async visitTag(tag: Xml.Tag, p: ExecutionContext): Promise<Xml | undefined> {
                const t = await super.visitTag(tag, p) as Xml.Tag;
                return t.name === "jsp:useBean" ? withAttributeValue(t, "scope", "session") : t;
            }
        };

        // when
        const after = await visitor.visit<Xml.Document>(fromJava, new ExecutionContext());

        // then
        expect(document.roots.filter(isTag).map(t => t.name)).toEqual(["jsp:useBean", "html"]);
        expect(getRoot(document)!.name).toEqual("jsp:useBean");
        expect(await TreePrinters.print(fromJava)).toEqual(text);
        expect(await javaRpc.rpc.print(after!)).toEqual(text.replace(`scope="request"`, `scope="session"`));
    });

    testJavaRpc("a Java recipe edits a document the TypeScript parser produced", async ({javaRpc: _javaRpc}) => {
        const spec = new RecipeSpec();
        spec.recipe = await prepareJavaRecipe("org.openrewrite.xml.ChangeTagAttribute", {
            elementName: "//Button",
            attributeName: "icon",
            newValue: "sap-icon://home"
        });
        await spec.rewriteRun(
            //language=xml
            xml(
                `
                  <mvc:View xmlns="sap.m" xmlns:mvc="sap.ui.core.mvc">
                      <!-- toolbar -->
                      <Button icon="sap-icon://hello-world" press=".onPress"/>
                      <Text text="&lt;hi&gt;"/>
                  </mvc:View>
                `,
                `
                  <mvc:View xmlns="sap.m" xmlns:mvc="sap.ui.core.mvc">
                      <!-- toolbar -->
                      <Button icon="sap-icon://home" press=".onPress"/>
                      <Text text="&lt;hi&gt;"/>
                  </mvc:View>
                `
            )
        );
    });
});
