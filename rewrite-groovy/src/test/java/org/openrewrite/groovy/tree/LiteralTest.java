/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.groovy.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.Issue;
import org.openrewrite.java.marker.OmitBraces;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RewriteTest;

import java.math.BigDecimal;
import java.math.BigInteger;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.groovy.Assertions.groovy;

@SuppressWarnings("GroovyUnusedAssignment")
class LiteralTest implements RewriteTest {

    @SuppressWarnings("GroovyConstantConditional")
    @Test
    void insideParentheses() {
        rewriteRun(
          groovy("(1)"),
          groovy("((1))")
        );
    }

    @Test
    void singleQuoteString() {
        rewriteRun(
          groovy(
            """
              'hello'
              """
          )
        );
    }

    @Test
    void regexPatternSingleQuoteString() {
        rewriteRun(
          groovy(
            """
              ~"hello"
              """
          )
        );
    }

    @Test
    void doubleQuoteString() {
        rewriteRun(
          groovy(
            """
              "hello"
              """
          )
        );
    }

    @Test
    void regexPatternDoubleQuoteString() {
        rewriteRun(
          groovy(
            """
              ~"hello"
              """
          )
        );
    }

    @Test
    void nullValue() {
        rewriteRun(
          groovy("null")
        );
    }

    @Test
    void boxedInt() {
        rewriteRun(
          groovy("Integer a = 1")
        );
    }

    @Test
    void tripleQuotedString() {
        rewriteRun(
          groovy(
            """
              \"""
                  " Hi "
              \"""
              """
          )
        );
    }

    @Test
    void regexPatternQuotedString() {
        rewriteRun(
          groovy(
            """
              ~\"""
                  " Hi "
              \"""
              """
          )
        );
    }

    @Test
    void slashString() {
        rewriteRun(
          groovy(
            """
              /.*"foo".*/
              """
          )
        );
    }

    @Test
    void regexPatternSlashString() {
        rewriteRun(
          groovy(
            """
              ~/foo/
              """
          )
        );
    }

    @Test
    void escapedString() {
        rewriteRun(
          groovy(
            """
              "f\\"o\\\\\\"o"
              """
          )
        );
    }

    @Test
    void gString() {
        rewriteRun(
          groovy(
            """
              " uid: ${ UUID.randomUUID() } "
              """
          )
        );
    }

    @Test
    void regexPatternGString() {
        rewriteRun(
          groovy(
            """
              ~"${ UUID.randomUUID() }"
              """
          )
        );
    }

    @Test
    void gStringNoCurlyBraces() {
        rewriteRun(
          groovy(
            """
              def foo = 1
              def s = "foo: $foo"
              """
          )
        );
    }

    @Test
    void gStringMultiPropertyAccess() {
        rewriteRun(
          groovy(
            """
              "$System.env.BAR_BAZ"
              """
          )
        );
    }

    @Test
    void emptyGString() {
        rewriteRun(
          groovy(
            """
              "${}"
              """
          )
        );
    }

    @Test
    void nestedGString() {
        rewriteRun(
          groovy(
            """
              " ${ " ${ " " } " } "
              """
          )
        );
    }

    @Test
    void gStringInterpolateString() {
        rewriteRun(
          groovy(
            """
              " ${""}\\n${" "} "
              """
          )
        );
    }

    @Test
    void gStringInterpolationFollowedByForwardSlash() {
        rewriteRun(
          groovy(
            """
              String s = "${ARTIFACTORY_URL}/plugins-release"
              """
          )
        );
    }

    @Test
    void gStringWithSpace() {
        rewriteRun(
          groovy(
            """
              String s = "${ ARTIFACTORY_URL }"
              """
          )
        );
    }

    @Test
    void gStringWithEscapedDelimiter() {
        rewriteRun(
          groovy(
            """
              String s = "<a href=\\"$url\\">${displayName}</a>"
              """
          )
        );
    }

    @Test
    void gStringWithStringLiteralsWithParentheses() {
        rewriteRun(
          groovy(
            """
              "Hello ${from(":-)").via(''':-|(''').via(":-)").to(':-(')}!"
              """
          )
        );
    }

    @Test
    void gStringWithIfElseExpression() {
        rewriteRun(
          groovy(
            """
              def x = "${if (true) { "a" } else { "b" }}"
              """
          )
        );
    }

    @Test
    void mapLiteral() {
        rewriteRun(
          groovy(
            """
              def person = [ name: 'sam' , age: 9000 ]
              """
          )
        );
    }

    @Test
    void numericLiterals() {
        rewriteRun(
          groovy(
            """
              float a = 0.1
              def b = 0.10f
              def c = -0.10f
              double d = 1.0d
              double e = -1.0d
              long f = +1L
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2752")
    @Test
    void numericLiteralsWithUnderscores() {
        rewriteRun(
          groovy(
            """
              def l1 = 10_000L
              def l2 = 10_000l
              def i = 10_000
              def d1 = 10_000d
              def d2 = 10_000D
              def f1 = 10_000f
              def f2 = -10_000.0F
              """
          )
        );
    }

    @Test
    void numericLiteralWithSpacing() {
        rewriteRun(
          groovy(
            """
              def a = -           0.10
              def b = +           0.10
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9750")
    @Test
    void numericLiteralsWithSignedExponent() {
        rewriteRun(
          groovy(
            """
              def a = 1.2E+12
              def b = 1.2e-3
              def c = 1e+5
              def d = 1.5E+3d
              def e = 2.5e-3f
              def f = 1E-5G
              def g = -1.2E-3
              def h = 1E5
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9750")
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "1.76244514319E+12|1.76244514319E+12",
      "1.2e-3|1.2e-3",
      "1e5+2|1e5",
      "0x1e+2|0x1e",
      "0X1E-2|0X1E"
    })
    void signedExponentIsPartOfTheLiteral(String expression, String firstLiteral) {
        rewriteRun(
          groovy(
            "def a = " + expression,
            spec -> spec.beforeRecipe(cu -> {
                J initializer = requireNonNull(((J.VariableDeclarations) cu.getStatements().getFirst())
                  .getVariables().getFirst().getInitializer());
                J.Literal literal = initializer instanceof J.Binary binary ?
                  (J.Literal) binary.getLeft() : (J.Literal) initializer;
                assertThat(literal.getValueSource()).isEqualTo(firstLiteral);
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9750")
    @Test
    void signedExponentInSpockWhereTable() {
        rewriteRun(
          groovy(
            """
              class S {
                def 't'() {
                  expect:
                  f(m) == r

                  where:
                  m || r
                  [createdAt: 1.76244514319E+12] || Optional.of(1762445143190)
                  [createdAt: 1.2e-3]            || Optional.empty()
                }
              }
              """
          )
        );
    }

    @Test
    void bigIntegerLiteral() {
        rewriteRun(
          groovy("def a = 1G", spec -> spec.beforeRecipe(cu ->
            assertValueAndType(cu, 1L, JavaType.Primitive.Long))),
          groovy("def a = 123456789012345678901234567890", spec -> spec.beforeRecipe(cu ->
            assertValueAndType(cu, new BigInteger("123456789012345678901234567890"), JavaType.Primitive.None)))
        );
    }

    private static void assertValueAndType(G.CompilationUnit cu, Object value, JavaType.Primitive type) {
        J.Literal initializer = requireNonNull((J.Literal) ((J.VariableDeclarations) cu.getStatements().getFirst())
          .getVariables().getFirst().getInitializer());
        assertThat(initializer.getValue()).isEqualTo(value);
        assertThat(initializer.getType()).isEqualTo(type);
    }

    @Test
    void literalValueAndTypeAgree() {
        rewriteRun(groovy(
            """
              def a = 1.8
              """,
            spec -> spec.beforeRecipe(cu -> {
                // Groovy AST represents 1.8 as a BigDecimal
                // Java AST would represent it as Double
                // Our AST could reasonably make either choice
                var initializer = requireNonNull((J.Literal) ((J.VariableDeclarations) cu.getStatements().getFirst())
                  .getVariables().getFirst().getInitializer());
                if (initializer.getType() == JavaType.Primitive.Double) {
                    assertThat(initializer.getValue()).isEqualTo(1.8);
                } else if (TypeUtils.isOfClassType(initializer.getType(), "java.math.BigDecimal")) {
                    assertThat(initializer.getValue()).isInstanceOf(BigDecimal.class);
                }
            })
          )
        );
    }

    @Test
    void multilineStringWithApostrophes() {
        rewriteRun(
          groovy(
            """
              def s = '''
                multiline
                string
                with apostrophes
              '''
              """
          )
        );
    }

    @Test
    void mapLiteralTrailingComma() {
        rewriteRun(
          groovy(
            """
              def a = [ foo : "bar" , ]
              """
          )
        );
    }

    @Test
    void gStringThatHasEmptyValueExpressionForUnknownReason() {
        rewriteRun(
          groovy(
            """
              def a = "${foo.bar}"
              def b = "${foo.bar}baz"
              """
          )
        );
    }

    @Test
    void escapeCharacters() {
        rewriteRun(
          groovy(
            """
              "\\\\\\\\n\\\\t"
              '\\\\n\\t'
              ///\\\\n\\t///
              """
          )
        );
    }

    @Test
    void differentiateEscapeFromLiteral() {
        rewriteRun(
          groovy(
            """
              '\t'
              '	'
              """
          )
        );
    }

    @Test
    void stringLiteralInParentheses() {
        rewriteRun(
          groovy(
            """
              def a = (       "-"  )
              """
          ),
          groovy(
            """
              def a = (("-"))
              """
          ),
          groovy(
            """
              from(":-)").via(''':-|(''').via(":-)").to(':-(')
              """
          )
        );
    }


    @Issue("https://github.com/openrewrite/rewrite/issues/8980")
    @Test
    void gStringInParentheses() {
        rewriteRun(
          groovy(
            """
              def t = 1
              def label = ("build.${t}")
              def cast = ( "build.${t}" ) as String
              """,
            spec -> spec.beforeRecipe(cu -> {
                J.Parentheses<?> parens = (J.Parentheses<?>) ((J.VariableDeclarations) cu.getStatements().get(1))
                  .getVariables().getFirst().getInitializer();
                assertThat(requireNonNull(parens).getTree()).isInstanceOf(G.GString.class);
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8981")
    @Test
    void statementsInsideGStringInterpolation() {
        rewriteRun(
          groovy(
            """
              def x = true
              def s = "${if (x) { return 'a' }; return ''}"
              def t = \"""#!/bin/bash
              ${if (x) {
                  return 'b'
              }
              return ''
              }
              \"""
              """,
            spec -> spec.beforeRecipe(cu -> {
                G.GString gString = (G.GString) requireNonNull(((J.VariableDeclarations) cu.getStatements().get(1))
                  .getVariables().getFirst().getInitializer());
                J.Block block = (J.Block) ((G.GString.Value) gString.getStrings().getFirst()).getTree();
                assertThat(block.getMarkers().findFirst(OmitBraces.class)).isPresent();
                assertThat(block.getStatements()).satisfiesExactly(
                  s -> assertThat(s).isInstanceOf(J.If.class),
                  s -> assertThat(s).isInstanceOf(J.Return.class)
                );
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5232")
    @Test
    void stringWithMultipleBackslashes() {
        rewriteRun(
          groovy(
            """
              "".replaceAll('\\\\', '/')
              "a\\b".replaceAll('\\\\', '/')
              """
          )
        );
    }

    @Test
    void slashyStrings() {
        rewriteRun(
          groovy(
            """
              def text = "irrelevant"
              def glassfishVersion = "1"
              println text =~ /^.*ClassPath Element.*glassfish-embedded-all-${glassfishVersion}.jar.*$/
              """
          ),
          groovy(
            """
              def pattern = /Price: $$\\d+/
              """
          ),
          groovy(
            """
              def pattern = /test$/
              """
          ),
          groovy(
            """
              def pattern = /$$foo $${bar} $$$$/
              """
          )
        );
    }

    @Test
    void dollarSlashyStrings() {
        rewriteRun(
          groovy(
            """
              def version = "1.0"
              def path = $/C:\\Program Files\\App-${version}\\bin/$
              """
          ),
          groovy(
            """
              def text = $/Price: $$100/$
              """
          ),
          groovy(
            """
              def path = $/C:/path/to/file/$
              """
          )
        );
    }

    @Test
    void patternSlashyStrings() {
        rewriteRun(
          groovy(
            """
              def version = "3.0"
              def pattern = ~/version-${version}\\.jar/
              """
          ),
          groovy(
            """
              def pattern = ~/$$\\d+\\.\\d+/
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9489")
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
      "'''a'''' | a'",
      "'''a''''' | a''",
      "\"\"\"a\"\"\"\" | a\"",
      "\"\"\"a\"\"\"\"\" | a\"\"",
      "''''''' | '",
    })
    void tripleQuotedStringEndingWithQuotes(String literal, String value) {
        rewriteRun(
          groovy("def s = " + literal + " + 'b'", spec -> spec.beforeRecipe(cu -> {
              J.Binary concat = (J.Binary) requireNonNull(((J.VariableDeclarations) cu.getStatements().getFirst())
                .getVariables().getFirst().getInitializer());
              J.Literal left = (J.Literal) concat.getLeft();
              assertThat(left.getValueSource()).isEqualTo(literal);
              assertThat(left.getValue()).isEqualTo(value);
          }))
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9489")
    @Test
    void tripleQuotedStringEndingWithQuoteInParentheses() {
        rewriteRun(
          groovy(
            """
              def s = ('''a'''') + ('b')
              """
          )
        );
    }

    @Test
    void escapeSequencesInString() {
        rewriteRun(
          groovy("def s = \"x\\ny\\tz\\u2605q\\\\r\\$w\"", spec -> spec.beforeRecipe(cu -> {
              J.Literal literal = initializerOf(cu);
              assertThat(literal.getValue()).isEqualTo("x\ny\tz\u2605q\\r$w");
              assertThat(literal.getValueSource()).isEqualTo("\"x\\ny\\tz\\u2605q\\\\r\\$w\"");
          }))
        );
    }

    @Test
    void slashyStringDoesNotProcessEscapes() {
        rewriteRun(
          groovy("def s = /x\\ny/", spec -> spec.beforeRecipe(cu ->
            assertThat(initializerOf(cu).getValue()).isEqualTo("x\\ny")))
        );
    }

    @Test
    void escapeSequenceInGStringFragment() {
        rewriteRun(
          groovy("def id = 1\ndef s = \"x\\ny${id}\"", spec -> spec.beforeRecipe(cu -> {
              G.GString gString = (G.GString) requireNonNull(((J.VariableDeclarations) cu.getStatements().get(1))
                .getVariables().getFirst().getInitializer());
              J.Literal fragment = (J.Literal) gString.getStrings().getFirst();
              assertThat(fragment.getValue()).isEqualTo("x\ny");
              assertThat(fragment.getValueSource()).isEqualTo("x\\ny");
          }))
        );
    }

    private static J.Literal initializerOf(G.CompilationUnit cu) {
        return requireNonNull((J.Literal) ((J.VariableDeclarations) cu.getStatements().getFirst())
          .getVariables().getFirst().getInitializer());
    }
}
