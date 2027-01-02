/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.javascript;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.javascript.rpc.JavaScriptRewriteRpc;
import org.openrewrite.javascript.tree.JS;
import org.openrewrite.javascript.tree.JSX;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class JavaScriptParserTest {
    JavaScriptParser parser;
    ExecutionContext ctx;

    @BeforeEach
    void before() {
//        JavaScriptRewriteRpc.setFactory(JavaScriptRewriteRpc.builder().inspectBrk(Paths.get("rewrite")));
        this.parser = JavaScriptParser.builder().build();
        this.ctx = new InMemoryExecutionContext();
    }

    @AfterEach
    void after() {
        JavaScriptRewriteRpc.shutdownCurrent();
    }

    @Test
    void helloJavaScript() {
        @Language("js")
        String helloWorld = """
          console.info("Hello " + 123n)
          """;
        Parser.Input input = Parser.Input.fromString(Path.of("helloworld.js"), helloWorld);
        Optional<SourceFile> javascript = parser.parseInputs(List.of(input), null, ctx).findFirst();
        assertThat(javascript).containsInstanceOf(JS.CompilationUnit.class);
        assertThat(javascript.get()).satisfies(cu ->
          assertThat(cu.getSourcePath()).isEqualTo(input.getPath()));
    }

    @Test
    void parseMultiple() {
        @Language("js")
        String helloWorld = """
          console.info("Hello world!")
          """;
        Parser.Input input1 = Parser.Input.fromString(Path.of("helloworld1.js"), helloWorld);
        Parser.Input input2 = Parser.Input.fromString(Path.of("helloworld2.js"), helloWorld);

        List<SourceFile> sourceFiles = parser.parseInputs(List.of(input1, input2), null, ctx).toList();
        assertThat(sourceFiles).hasSize(2);
        assertThat(sourceFiles).allSatisfy(cu ->
          assertThat(cu).isInstanceOf(JS.CompilationUnit.class)
        );
    }

    @Test
    void helloTypeScript() {
        @Language("ts")
        String helloWorld = """
          const message: string = "Hello world!";
          console.info(message);
          """;
        Parser.Input input = Parser.Input.fromString(Path.of("helloworld.ts"), helloWorld);
        Optional<SourceFile> typescript = parser.parseInputs(List.of(input), Path.of("helloworld.ts").toAbsolutePath().getParent(), ctx).findFirst();
        assertThat(typescript).containsInstanceOf(JS.CompilationUnit.class);
        assertThat(typescript.get()).satisfies(cu ->
          assertThat(cu.getSourcePath()).isEqualTo(input.getPath()));
    }

    @Test
    void jsxTagCarriesMethodTypeOfItsComponent() {
        // given
        @Language("tsx")
        String script = """
          function Counter(props: {n?: number, children?: unknown}) { return null; }
          const a = <Counter n={1}/>;
          const b = <Counter><div/></Counter>;
          """;
        Parser.Input input = Parser.Input.fromString(Path.of("counter.tsx"), script);

        // when
        SourceFile tsx = parser.parseInputs(List.of(input), Path.of("counter.tsx").toAbsolutePath().getParent(), ctx)
          .findFirst().orElseThrow();
        List<String> tags = new ArrayList<>();
        new JavaScriptIsoVisitor<Integer>() {
            @Override
            public JSX.Tag visitJsxTag(JSX.Tag tag, Integer p) {
                JavaType.Method methodType = tag.getMethodType();
                tags.add(methodType == null ? "none" : methodType.getDeclaringType().getFullyQualifiedName() + "#" + methodType.getName());
                return super.visitJsxTag(tag, p);
            }
        }.visit(tsx, 0);

        // then
        assertThat(tsx).isInstanceOf(JS.CompilationUnit.class);
        assertThat(tags).containsExactly("counter#Counter", "counter#Counter", "none");
    }

    @SuppressWarnings({"TypeScriptUnresolvedReference", "HtmlUnknownAttribute"})
    @Test
    void tsx() {
        @Language("tsx")
        String script = """
          import React from 'react';

          const JSXConstructsExample = () => {
            // Props object for spread attribute demonstration
            const buttonProps = {
              className: 'test-button',
              disabled: false,
              'data-testid': 'spread-button'
            };

            const linkProps = {
              href: 'https://example.com',
              target: '_blank',
              rel: 'noopener noreferrer'
            };

            return (
              <React.Fragment>
                {/* Fragment - wrapping multiple elements without extra DOM node */}

                {/* Basic JSX Element with attributes */}
                <div className="container" id="main-container" data-test="element-example">
                  <h1 title="Main heading">JSX Constructs Test</h1>

                  {/* Element with spread attributes */}
                  <button {...buttonProps} onClick={() => alert('Spread attributes work!')}>
                    Button with Spread Props
                  </button>

                  {/* Another spread attribute example */}
                  <a {...linkProps}>Link with Spread Props</a>

                  {/* Namespace example (commonly used with SVG) */}
                  <svg width="50" height="50" xmlns="http://www.w3.org/2000/svg">
                    <circle
                      cx="25"
                      cy="25"
                      r="20"
                      fill="blue"
                      xmlns:custom="http://example.com/custom"
                      custom:attribute="namespace-example"
                    />
                  </svg>

                  {/* Mixed attributes: regular, spread, and namespaced */}
                  <div
                    className="mixed-example"
                    {...{ 'data-spread': 'true', role: 'region' }}
                    aria:label="Mixed attributes example"
                    style={{ padding: '10px', border: '1px solid #ccc' }}
                  >
                    <p>This div uses regular attributes, spread attributes, and namespaced attributes</p>
                  </div>

                  {/* JSX elements with generics */}
                  <DataTable<User> data={[]} />
                  <Component<string, number> prop="value" />
                  <Form<FormData> onSubmit={() => {}}>
                    <Input name="username" />
                  </Form>
                </div>

                {/* Short fragment syntax */}
                <>
                  <p>This paragraph is in a short fragment syntax</p>
                  <span>Along with this span</span>
                </>
              </React.Fragment>
            );
          };

          export default JSXConstructsExample;
          """;
        Parser.Input input = Parser.Input.fromString(Path.of("helloworld.tsx"), script);
        Optional<SourceFile> typescript = parser.parseInputs(List.of(input), null, ctx).findFirst();
        assertThat(typescript).containsInstanceOf(JS.CompilationUnit.class);
        assertThat(typescript.get()).satisfies(cu ->
          assertThat(cu.getSourcePath()).isEqualTo(input.getPath()));

        // Shutdown RPC to force sending full LST for print
        JavaScriptRewriteRpc.shutdownCurrent();
        assertThat(typescript.get()).satisfies(cu ->
          assertThat(cu.printAll()).isEqualTo(script));
    }

    @Test
    void unicodeEscapes() {
        @Language("js")
        String script = """
          const greeting = "\\u0048\\u0065\\u006C\\u006C\\u006F";
          console.log(greeting);
          """;
        Parser.Input input = Parser.Input.fromString(Path.of("unicode.js"), script);
        Optional<SourceFile> javascript = parser.parseInputs(List.of(input), null, ctx).findFirst();
        assertThat(javascript).containsInstanceOf(JS.CompilationUnit.class);
        assertThat(javascript.get().printAll()).isEqualTo(script);
    }

    @Test
    void surrogatePairUnicodeEscapes() {
        @Language("js")
        String script = """
          const emoji = "\\uD83D\\uDE00";
          console.log(emoji);
          """;
        Parser.Input input = Parser.Input.fromString(Path.of("unicode-surrogate.js"), script);
        Optional<SourceFile> javascript = parser.parseInputs(List.of(input), null, ctx).findFirst();
        assertThat(javascript).containsInstanceOf(JS.CompilationUnit.class);
        JS.CompilationUnit cu = (JS.CompilationUnit) javascript.get();
        J.VariableDeclarations varDecl = (J.VariableDeclarations) cu.getStatements().get(0);
        J.Literal literal = (J.Literal) varDecl.getVariables().get(0).getInitializer();
        assertThat(literal.getUnicodeEscapes()).satisfiesExactly(
          esc -> assertThat(esc.getCodePoint()).isEqualTo("D83D"),
          esc -> assertThat(esc.getCodePoint()).isEqualTo("DE00")
        );
        assertThat(cu.printAll()).isEqualTo(script);
    }

    @Test
    void stringLiteralModuleExportNames() {
        @Language("js")
        String script = """
          import { "a-b" as ab, "\\0 add" as add } from "./x";
          export { ab as "c-d", "e f" as "g h" } from "./y";
          export { "link-a-class" as linkAClass } from "./z.module.css";
          export { "a-b" } from "./w";
          """;
        Parser.Input input = Parser.Input.fromString(Path.of("module-export-names.js"), script);
        Optional<SourceFile> javascript = parser.parseInputs(List.of(input), null, ctx).findFirst();
        assertThat(javascript).containsInstanceOf(JS.CompilationUnit.class);
        assertThat(javascript.get().printAll()).isEqualTo(script);
    }

    @Test
    @Disabled
    void complexTypeScript() throws Exception {
        URL url = URI.create("https://raw.githubusercontent.com/sinclairzx81/typebox/f958156785350aa052c5f822bc2970d0945d887b/src/syntax/parser.ts").toURL();
        Parser.Input input = new Parser.Input(Path.of("parser.ts"), null, () -> {
            try {
                return url.openStream();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Optional<SourceFile> typescript = parser.parseInputs(List.of(input), null, ctx).findFirst();
        assertThat(typescript).containsInstanceOf(JS.CompilationUnit.class);
    }

    @Test
    void numberTooLargeForDouble() {
        @Language("js")
        String number = "const a = 2e999;";
        Parser.Input input = Parser.Input.fromString(Path.of("number.js"), number);

        SourceFile cu = parser.parseInputs(List.of(input), null, ctx).findFirst().orElseThrow();
        assertThat(cu).isInstanceOf(JS.CompilationUnit.class);
        List<Object> values = new ArrayList<>();
        new JavaScriptVisitor<Integer>() {
            @Override
            public J visitLiteral(J.Literal literal, Integer p) {
                values.add(literal.getValue());
                return literal;
            }
        }.visit(cu, 0);
        assertThat(values).containsExactly(Double.POSITIVE_INFINITY);
    }

    @Test
    void yieldWithoutValue() {
        @Language("js")
        String generator = """
          function* f() {
              yield;
          }
          """;
        Parser.Input input = Parser.Input.fromString(Path.of("generator.js"), generator);

        assertThat(parser.parseInputs(List.of(input), null, ctx)).singleElement()
          .isInstanceOf(JS.CompilationUnit.class);
    }
}
