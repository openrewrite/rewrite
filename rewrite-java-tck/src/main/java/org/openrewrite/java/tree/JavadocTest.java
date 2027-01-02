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
package org.openrewrite.java.tree;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.SourceFile;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.MinimumJava11;
import org.openrewrite.java.MinimumJava25;
import org.openrewrite.java.OrderImports;
import org.openrewrite.java.format.AutoFormat;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.openrewrite.java.Assertions.java;

@SuppressWarnings({"JavadocDeclaration", "TrailingWhitespacesInTextBlock", "TextBlockMigration", "RedundantThrows", "ConcatenationWithEmptyString"})
class JavadocTest implements RewriteTest {

    @SuppressWarnings("JavadocReference")
    @Test
    void javadocs() {
        rewriteRun(
          java(
            """
              import java.util.List;

              /**
               *   {@link List#add(Object) } refers to import
               * @param Something that spans
               * multiple lines.
               */
              class Test {
                  /**   the position of the first body element or tag is relative to the index beginning after the last contiguous whitespace following '**' */
                  Integer n;

                  /**
                   * {@link int}
                   */
                  class Inner {
                      Integer n;

                      /**
                       * {@link #n} refers to Inner
                       */
                      void test() {
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void singleLineJavadocText() {
        rewriteRun(
          java(
            """
              /**   test */
              class Test {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1076")
    @Test
    void javaDocWithMultipleLeadingAsterisks() {
        rewriteRun(
          java(
            """
              /** ** * First '*' characters are treated as a margin until a non '*' is parsed.
               ** * @throws IOException validate cursor position.
               */
              class Test {
              }
               """
          )
        );
    }

    // All blank **********************************************************
    @Test
    void allBlank() {
        rewriteRun(
          java(
            """
              /**   */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void allBlankMultiline() {
        rewriteRun(
          java(
            """
              /**
               *
               *
               */
              class Test {
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/965")
    @Test
    void emptyJavadoc() {
        rewriteRun(
          java(
            """
              class Test {
                  /***/
                  void empty() {}
                  /**
                   */
                  void onlyNewLine() {}
              }
              """
          )
        );
    }

    // Javadoc Annotations **********************************************

    // author
    @Test
    void author() {
        rewriteRun(
          java(
            """
              /**
               * @author name
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void authorPostFixedNumber() {
        rewriteRun(
          java(
            """
              /**
               * @author FirstName LastName 42
               *
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    // code
    @Test
    void code() {
        rewriteRun(
          java(
            """
              /** {@code int n = 1; } */
              class Test {
              }
              """
          )
        );
    }

    // deprecated
    @Test
    void deprecated() {
        rewriteRun(
          java(
            """
              /**
               * @deprecated reason
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    // docComment
    @Test
    void htmlComment() {
        rewriteRun(
          java(
            """
              /** <!-- comment --> */
              class Test {
              }
              """
          )
        );
    }

    // docRoot
    @Test
    void docRoot() {
        rewriteRun(
          java(
            """
              /**
               * See the <a href="{@docRoot}/copyright.html">Copyright</a>.
               */
              class Test {
              }
              """
          )
        );
    }

    // docType
    @Test
    void doctype() {
        rewriteRun(
          java(
            """
              /** <!doctype text > test */
              class Test {
              }
              """
          )
        );
    }

    // attributes (<a href>)
    @Test
    void multilineAttribute() {
        rewriteRun(
          java(
            """
              /**
               * <a href="
               * https://...html">
               * label</a>.
               */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void valuelessAndEmptyUnquotedAttributes() {
        rewriteRun(
          java(
            """
              /**
               * See <a href>here</a> and <a href=>there</a>.
               */
              class Test {
              }
              """
          )
        );
    }

    // elements (<p></p> or <p/>).
    @Issue("https://github.com/openrewrite/rewrite/issues/1026")
    @Test
    void selfClosingHTMLElement() {
        rewriteRun(
          java(
            """
              /**
               *<p/>
               * text
               */
              class Test {
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1047")
    @Test
    void preserveWhitespaceBeforeHTMLElement() {
        rewriteRun(
          java(
            """
              /**
               * <p>
               * <p/>
               * text <br>
               * text <br/>
               */
              class Test {
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1089")
    @Test
    void whitespaceBeforeSelfClosingElement() {
        rewriteRun(
          java(
            """
              package org.foo;

              /**
               * Type of an Opening Time.
               * <ul>
               * <li>DELIVERY (text a)</li>
               * <li>PICKUP (text b)</li> <br />
               * </ul>
               */
              public enum OpenTimeType {
                  DELIVERY,
                  PICKUP
              }
              """
          )
        );
    }

    // erroneous
    @Test
    void multipleLineErroneous() {
        rewriteRun(
          java(
            """
              /**
               * @see this
               * or that
               */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void erroneous() {
        rewriteRun(
          java(
            """
              /** {@version this is an erroneous tag } */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void unknownTags() {
        rewriteRun(
          java(
            """
              /**
               * See the {@unknown}.
               * @unknown uh oh
               */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void unicodeEscapedCharAsHtmlElementName() {
        // https://moderneinc.slack.com/archives/C06K78R5M4J/p1776321855348559
        // The source literally contains the 6-character escape sequence `\u00ef`,
        // which the Java compiler expands to `\u00ef` before the Javadoc parser sees it.
        rewriteRun(
          java(
            "package com.foo;\n" +
            "\n" +
            "public class ArrayByte {\n" +
            "  /**\n" +
            "   * Replaces the element at the specified position in this ArrayByte\n" +
            "   * with the specified element. <\\u00ef>\n" +
            "   *\n" +
            "   * @param  index the index of the element to be replaced.\n" +
            "   * @param  element the element to be stored at the specified position.\n" +
            "   * @return the element which was previously at the specified position.\n" +
            "   * @exception ArrayIndexOutOfBoundsException if index is out of range.\n" +
            "   */\n" +
            "  public byte set(int index, byte element) { return 0; }\n" +
            "}\n"
          )
        );
    }

    // entity
    @Test
    void htmlEntity() {
        rewriteRun(
          java(
            """
              /** &amp; &amp ; &#12; */
              class Test {
              }
              """
          )
        );
    }

    @SuppressWarnings("JavadocReference")
    @Test
    void exception() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.builder().identifiers(false).build()),
          java(
            """
              public class A {
                  /**
                   * @exception ex
                   */
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void hidden() {
        rewriteRun(
          java(
            """
              /**
               * @hidden value
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void indexOnly() {
        rewriteRun(
          java(
            """
              /**
               * {@index}
               * {@index
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/971")
    @Test
    void indexNoDescription() {
        rewriteRun(
          java(
            """
              /**
               * {@index term}
               * {@index term
               */
              class Test {
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/971")
    @Test
    void indexTermAndDescription() {
        rewriteRun(
          java(
            """
              /**
               * {@index term description}
               * {@index term description
               */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void inheritDoc() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * {@inheritDoc}
                   * @return {@inheritDoc}
                   */
                  void test() {
                  }
              }
              """
          )
        );
    }

    // link
    // linkplain
    @Test
    void noMarginJavadocFirstLineTrailingWhitespace() {
        rewriteRun(
          java(
            """
              /**
                 {@link int}
              */
              class Test {}
              """
          )
        );
    }


    @Test
    void leftMargin() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                     {@link int}
                  */
                  String s;
              }
              """
          )
        );
    }

    @Test
    void noMarginJavadoc() {
        rewriteRun(
          java(
            """
              /**
                 {@link int}
              */
              class Test {}
              """
          )
        );
    }

    @Test
    void singleLineJavadoc() {
        rewriteRun(
          java(
            """
              /**   {@link int} */
              class Test {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1274")
    @Test
    void whitespaceBeforeAndAfterDelimiter() {
        rewriteRun(
          java(
            """
              import java.util.Map;

              /**
               * {@link Map< String , Integer > }
               */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void fullyQualifiedLink() {
        rewriteRun(
          java(
            """
              /**
               * {@link java.util.List}
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void fullyQualifiedParameterizedTypeLink() {
        rewriteRun(
          java(
            """
              /**
               * {@link java.util.List<String>}
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void fullyQualifiedMethodLink() {
        rewriteRun(
          java(
            """
              /**
               * {@link java.util.List#add(Object) }
               */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void fieldLink() {
        rewriteRun(
          java(
            """
              import java.nio.charset.StandardCharsets;

              /**
               *   {@link StandardCharsets#UTF_8 }
               *   {@linkplain StandardCharsets#UTF_8 }
               */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void thisFieldLink() {
        rewriteRun(
          java(
            """
              /**
               *   {@link #n }
               */
              class Test {
                  int n;
              }
              """
          )
        );
    }

    @Test
    void thisMethodLink() {
        rewriteRun(
          java(
            """
              /**
               *   {@link #test(Integer) }
               */
              class Test {
                  void test(Integer a) {}
              }
              """
          )
        );
    }

    @Test
    void thisConstructorLink() {
        rewriteRun(
          java(
            """
              /**
               * {@link #Test(Integer) }
               */
              class Test {
                  Test(Integer a) {}
              }
              """
          )
        );
    }

    @Test
    void thisConstructorLinkInnerClass() {
        rewriteRun(
          java(
            """
              class Outer {
                  class Test {
                      Test(Integer a) {}
                      /**
                       * Use: {@link #Test(Integer) }
                       */
                      Test of(Integer a) {}
                  }
              }
              """
          )
        );
    }

    @Test
    void primitiveLink() {
        rewriteRun(
          java(
            """
              /**
               * Line 1
               * Line 2
               * {@link int}
               * @param <T> t
               */
              class Test<T> {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1274")
    @Test
    void multiParameterizedType() {
        rewriteRun(
          java(
            """
              import java.util.Map;

              /**
               * {@link Map<String, Map<String, Integer>>} multiple parameterized type
               */
              class Test {
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1274")
    @Test
    void parameterizedType() {
        rewriteRun(
          java(
            """
              import java.util.List;

              class Test {
                  /**
                   * @return - {@link List<String>} - description.
                   * @throws Exception - exception.
                   */
                  List<String> method() throws Exception {
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("JavadocReference")
    @Test
    void multipleReferenceParameters() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.builder().identifiers(false).build()),
          java(
            """
              class Test {
                  /**
                   * {@link ListenerUtils#getExceptionFromHeader(ConsumerRecord, String, LogAccessor)}
                   */
                  void test() {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/963")
    @Test
    void blankLink() {
        rewriteRun(
          java(
            """
              /**
               * {@link}
               */
              class Test {
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/968")
    @SuppressWarnings("JavadocReference")
    @Test
    void missingBracket() {
        rewriteRun(
          java(
            """
              /**
               * {@link missing.bracket
               */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void methodReferenceNoParameters() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * {@linkplain Thread#interrupt}
                   */
                  boolean test();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/967")
    @SuppressWarnings("JavadocReference")
    @Test
    void multilineLink() {
        rewriteRun(
          java(
            """
              /**
               * {@link
               * multiline}.
               */
              class Test {
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/964")
    @Test
    void constructorLink() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * {@link java.util.List()}
                   */
                  void test() {
                  }
              }
              """
          )
        );
    }

    // literal
    @Test
    void literal() {
        rewriteRun(
          java(
            """
              public class A {
                  /**
                   * @literal
                   */
                  void method() {}
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/942")
    @Test
    void nullLiteral() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * {@literal null}.
                   */
                  boolean test();
              }
              """
          )
        );
    }

    @Test
    void emptyParam() {
        rewriteRun(
          java(
            """
              public class A {
                  /**
                   * @param
                   */
                  void method(int val) {}
              }
              """
          )
        );
    }

    @Test
    void param() {
        rewriteRun(
          java(
            """
              public class A {
                  /**
                   * @param val
                   */
                  void method(int val) {}
              }
              """
          )
        );
    }

    @Test
    void singleLineParam() {
        rewriteRun(
          java(
            """
              /**   @param <T> t */
              class Test<T> {}
              """
          )
        );
    }

    @Test
    void lineBreakInParam() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * @param <
                   *   T> t hi
                   * @param
                   *   val
                   */
                  <T> boolean test(int val);
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1412")
    @Test
    void paramWithMultilineHtmlAttributeNewLineBeforeEquals() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * @param contentType <a href
                   *    = "https://www..."> label</a>
                   */
                  boolean test(int contentType);
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/941")
    @Test
    void paramWithMultilineHtmlAttribute() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * @param contentType <a href=
                   *                    "https://www...">
                   *                    label</a>
                   */
                  boolean test(int contentType);
              }
              """
          )
        );
    }

    @Test
    void descriptionOnNewLine() {
        rewriteRun(
          java(
            """
              public class Test {
                   /**
                    * @param name
                    *            a name
                    */
                  void test(String name) {
                  }
              }
              """
          )
        );
    }

    // provides
    @Test
    void provide() {
        rewriteRun(
          java(
            """
              public class A {
                  /**
                   * @provides int
                   */
                  void method(int val) {}
              }
              """
          )
        );
    }

    // return
    @Test
    void returnTag() {
        rewriteRun(
          java(
            """
              public class A {
                  /**
                   * @return id
                   */
                  int method(int val) {}
              }
              """
          )
        );
    }

    @Test
    void returnWithoutMargin() {
        rewriteRun(
          java(
            """
              public class Test {
                  /** Text
                   @return No margin
                   */
                  public int test() {
                      return 0;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/8114")
    @Test
    void seeMethodReferenceWithNamedParameter() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * @see #bar(String str)
                   */
                  void foo() {
                  }

                  void bar(String str) {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/8114")
    @Test
    void seeMethodReferenceWithNamedParameters() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * @see #bar(String str, int count)
                   */
                  void foo() {
                  }

                  void bar(String str, int count) {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/8114")
    @Test
    void linkMethodReferenceWithNamedVarargsParameter() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * {@link #bar(String... strs)}
                   */
                  void foo() {
                  }

                  void bar(String... strs) {
                  }
              }
              """
          )
        );
    }

    // see
    @Test
    void see() {
        rewriteRun(
          java(
            """
              /**
               * @see "Create link via quotes"
               * @see java.lang.Comparable#compareTo(Object) label
               * @see <a href="https://link.here">label</a>
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void seeWithRefInInterface() {
        rewriteRun(
          java(
            """
                import javax.swing.text.html.HTML.Tag;

                interface HtmlMarkup {
                    Tag H1 = Tag.H1;
                }
                """
          ),
          java(
            """
              interface Test extends HtmlMarkup {
                  /**
                   * @see #H1
                   */
                 void onSectionTitle();
              }
              """
          )
        );
    }

    @Test
    void seeWithRefInSuperclass() {
        rewriteRun(
          java(
            """
                import javax.swing.text.html.HTML.Tag;

                abstract class HtmlMarkup {
                    Tag H1 = Tag.H1;
                }
                """
          ),
          java(
            """
              class Test extends HtmlMarkup {
                  /**
                   * @see #H1
                   */
                  void onSectionTitle() {}
              }
              """
          )
        );
    }

    @Test
    void seeWithRefInSuperclassBecauseSuperclassFieldsTakesPresenceOverInterfaceFields() {
        rewriteRun(
          java(
            """
                import javax.swing.text.html.HTML.Tag;

                interface HtmlMarkupI {
                    Tag H1 = Tag.H1;
                }

                abstract class HtmlMarkup2 implements HtmlMarkupI {
                    String H1 = "aa";
                }

                abstract class HtmlMarkup extends HtmlMarkup2 implements HtmlMarkupI {
                }
                """
          ),
          java(
            """
              class Test extends HtmlMarkup implements HtmlMarkupI {
                  /**
                    * @see #H1
                    */
                    void onSectionTitle() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> assertTrue(TypeUtils.isAssignableTo("java.lang.String", cu.getTypesInUse().getVariables().iterator().next().getType())))
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/7228")
    @Test
    void seeWithFieldRefOnExternalType() {
        rewriteRun(
          java(
            """
                class Node {
                    static final int LEAF = 1;
                }
                """
          ),
          java(
            """
              class Test {
                  /**
                   * @see Node#LEAF
                   */
                  boolean isLeaf() { return false; }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(cu.getTypesInUse().getVariables()).isNotEmpty();
                assertThat(cu.getTypesInUse().getVariables().iterator().next().getName()).isEqualTo("LEAF");
            })
          )
        );
    }

    @Test
    void methodFound() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * @see java.io.ByteArrayOutputStream#toString(String)
                   */
                  boolean test();
              }
              """
          )
        );
    }

    @Test
    void methodFoundInInterface() {
        rewriteRun(
          java(
            """
                interface SomeInterface {
                  boolean test();
                }
                """
          ),
          java(
            """
              interface Test extends SomeInterface {
                  /**
                   * @see #test()
                   */
                 void method();
              }
              """
          )
        );
    }

    @Test
    void methodFoundInSuperclass() {
        rewriteRun(
          java(
            """
                class SomeParent {
                    boolean test() {}
                }
                """
          ),
          java(
            """
              class Test extends SomeParent {
                  /**
                   * @see #test()
                   */
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void methodFoundInSuperclassBecauseSuperclassFieldsTakesPresenceOverInterfaceFields() {
        rewriteRun(
          java(
            """
                import javax.swing.text.html.HTML.Tag;

                interface SomeInterface {
                    int test();
                }

                abstract class SomeParent2 implements SomeInterface {
                    abstract boolean test();
                }

                abstract class SomeParent extends SomeParent2 implements SomeInterface {
                }
                """
          ),
          java(
            """
              class Test extends SomeParent implements SomeInterface {
                  /**
                    * @see #test()
                    */
                    void method() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertEquals("test", cu.getTypesInUse().getUsedMethods().iterator().next().getName());
                assertEquals("SomeParent2", cu.getTypesInUse().getUsedMethods().iterator().next().getDeclaringType().getFullyQualifiedName());
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/945")
    @SuppressWarnings("JavadocReference")
    @Test
    void methodNotFound() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.builder().methodInvocations(false).build()),
          java(
            """
              interface Test {
                  /**
                   * @see Math#cosine(double)
                   */
                  boolean test();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/944")
    @SuppressWarnings("JavadocReference")
    @Test
    void typeNotFound() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.builder().identifiers(false).build()),
          java(
            """
              interface Test {
                  /**
                   * {@link SymbolThatCannotBeFound}
                   * @see Mathy#cos(double)
                   */
                  boolean test();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/941")
    @Test
    void seeWithMultilineAttribute() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * @see <a href="https://www...">
                   *            label</a>
                   */
                  boolean test();
              }
              """
          )
        );
    }

    @Test
    void serial() {
        rewriteRun(
          java(
            """
              /**
               * @serial
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void serialData() {
        rewriteRun(
          java(
            """
              /**
               * @serialData
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void since() {
        rewriteRun(
          java(
            """
              /** @since 1.0 */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void summary() {
        rewriteRun(
          java(
            """
              /** {@summary test description } */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void uses() {
        rewriteRun(
          java(
            """
              /** @uses Test for something */
              class Test {
                  /** @uses Test for something */
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void throwsException() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * @throws Exception
                   */
                  <T> T test(String t) throws Exception {
                      return null;
                  }
              }
              """
          )
        );
    }

    // value
    @Test
    void value() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * The value of this constant is {@value}.
                   */
                  public static final String SCRIPT_START = "<script>";

                  /**
                   * {@value Test#SCRIPT_START}
                   */
                  void test() {
                  }
              }
              """
          )
        );
    }

    // version
    @Test
    void version() {
        rewriteRun(
          java(
            """
              /**
               * @version 1.0.0
               */
              public class A {
                  void method() {}
              }
              """
          )
        );
    }

    // Whitespace
    @Test
    void starMarginWithFirstLineLeadingSpace() {
        rewriteRun(
          java(
            """
              /**
                *       Line 1
                */
              class Test<T> {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2139")
    @SuppressWarnings("JavadocBlankLines")
    @Test
    void javaDocEndsOnSameLine() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Javadoc
                   *
                   * **/
                  void method() {}
              }
              """
          )
        );
    }

    @Test
    void preCodeBlockWithNewlineAfterOpeningTag() {
        rewriteRun(
          java(
            """
              /**
               * <p>Example:
               *
               * <pre><code>
               *   class Outer {
               *     static class Inner {
               *     }
               *   }
               * </code></pre>
               */
              public @interface Test {
              }
              """
          )
        );
    }

    @Test
    void preCodeBlockTwoInstances() {
        rewriteRun(
          java(
            """
              /**
               * <pre><code>
               *   first block
               * </code></pre>
               *
               * <pre><code>
               *   second block
               * </code></pre>
               */
              public @interface Test {
              }
              """
          )
        );
    }

    @Test
    void preCodeBlockWithInlineLiteralTag() {
        rewriteRun(
          java(
            """
              /**
               * Defines a Hilt component.
               *
               * <p>Example defining a root component, {@code ParentComponent}:
               *
               * <pre><code>
               *   {@literal @}ParentScoped
               *   {@literal @}DefineComponent
               *   interface ParentComponent {}
               * </code></pre>
               */
              public @interface Test {
              }
              """
          )
        );
    }

    @Test
    void preCodeBlockSameLineAsText() {
        rewriteRun(
          java(
            """
              /**
               * Some text <pre><code>
               *   content
               * </code></pre>
               */
              public @interface Test {
              }
              """
          )
        );
    }

    // Java 25's Javadoc parser emits "// comment" inside <pre><code> blocks as nodes whose body lacks
    // the leading space after the margin asterisk. The visitText whitespace compensation must re-insert
    // that space before the "//" (not after it), otherwise "* // comment" reprints as "*//  comment".
    @Issue("https://github.com/openrewrite/rewrite/issues/8002")
    @Test
    void lineCommentInPreCodeBlockIsIdempotent() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Example:
                   * <pre><code class='java'>
                   *
                   * // assertions will pass
                   * assertThat(1).isEqualTo(1);
                   *
                   * </code></pre>
                   */
                  void method() {}
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8002")
    @Test
    void lineCommentDirectlyAfterAsteriskSpaceIsIdempotent() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * <pre><code>
                   * // line comment
                   * int x = 1;
                   * </code></pre>
                   */
                  void method() {}
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8002")
    @Test
    void lineCommentInPreBlockWithMultipleLines() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Description.
                   * <pre><code class='java'>
                   *
                   * // first comment
                   * doSomething();
                   * // second comment
                   * doSomethingElse();
                   *
                   * </code></pre>
                   */
                  void method() {}
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1409")
    @Test
    void trailingWhitespaceWithWhitespaceOnEmptyLine() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Text with trailing whitespace.
                   *
                   * @param arg desc
                   */
                  void method(String arg) {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1094")
    @Test
    void trailingWhitespaceAfterText() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Text with trailing whitespace.
                   * More trailing whitespace
                   */
                  void method() {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1094")
    @Test
    void trailingWhitespaceAfterAnnotation() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * @param arg test text.
                   * More trailing whitespace
                   */
                  void method(String arg) {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/957")
    @Test
    void commentMissingMultipleAsterisks() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * JavaDoc
                      1st new line.
                      2nd new line.
                   * text
                   */
                  void test() {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1397")
    @Test
    void textWithBlankNewLines() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                  * JavaDocs treats whitespace differently when new lines exist


                  * with whitespace that is contained in pure text.
                  */
                  void method() {}
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1374")
    @Test
    void tagAfterBlankNewLines() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * New lines with whitespace followed by a param.


                   * @return void
                   */
                  void method() {
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("JavadocReference")
    @Test
    void consecutiveLineBreaksWithNoMargin() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * @param oboFile the file to be parsed

                   * @return the ontology represented as a BioJava ontology file
                   */
                  void test() {
                  }
              }
              """
          )
        );
    }

    @Test
    void whitespaceBeforeNonLeadingText() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * @return <code>true</code>
                   * <code>false</code> non-leading text.
                   */
                  boolean test();
              }
              """
          )
        );
    }

    @SuppressWarnings("JavadocReference")
    @Test
    void multipleLinesBeforeTag() {
        rewriteRun(
          java(
            """
              /**
               * Note
               *
               * @see CoreJackson2Module
               */
              public class Test {
              }
              """
          )
        );
    }

    @Test
    void whitespaceOnBlankLineBetweenBodyAndTags() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * Returns something.
                   *
                   * @return true
                   */
                  boolean test();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2046")
    @Test
    void trailingWhitespaceAndMultilineMargin() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * Text followed by whitespace, and multiple new lines with/without whitespace.
                   *
                   *
                   */
                  void method();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1078")
    @Test
    void seeWithMultilineMethodInvocation() {
        rewriteRun(
          java(
            """
              import java.lang.Math;

              interface Test {
                  /**
                   * @see Math#pow(
                   *
                   *    double
                   *
                   *
                   *    ,
                   * double
                   *
                   * )
                   */
                  boolean test();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/980")
    @Test
    void javaDocWithCRLF() {
        rewriteRun(
          java("" +
                          "/**\r\n" +
                          " * JavaDoc.\r\n" +
                          " */\r\n" +
                          "public class A {\r\n" +
                          "}"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1411")
    @Test
    void noMarginWithCRLF() {
        rewriteRun(
          java("" +
                          "/**\r\n" +
                          " * Line 1.\r\n" +
                          "   Text with no margin.\r\n" +
                          " */\r\n" +
                          "public class A {\r\n" +
                          "}"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1411")
    @Test
    void emptyLinesWithCRLF() {
        rewriteRun(
          java("" +
                          "public class A {\r\n" +
                          "  /** Text \r\n" +
                          "         \r\n" +
                          "         \r\n" +
                          "     @param arg0 desc\r\n" +
                          "   */\r\n" +
                          "  void method(int arg0) {}\r\n" +
                          "}"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/976")
    @Test
    void multilineJavaDocWithCRLF() {
        rewriteRun(
          java("" +
                          "/**\r\n" +
                          " * Line 1.\r\n" +
                          " * Line 2.\r\n" +
                          " */\r\n" +
                          "public class A {\r\n" +
                          "    /**\r\n" +
                          "     * Line 1.\r\n" +
                          "     * Line 2.\r\n" +
                          "     */\r\n" +
                          "    void method() {}\r\n" +
                          "}"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/976")
    @SuppressWarnings("RedundantThrows")
    @Test
    void multilineWithThrowsAndCRLF() {
        rewriteRun(
          java("" +
                          "import java.io.IOException;\r\n" +
                          "\r\n" +
                          "public class A {\r\n" +
                          "    /**\r\n" +
                          "     * Line 1.\r\n" +
                          "     * Line 2.\r\n" +
                          "     * @throws IOException text.\r\n" +
                          "     */\r\n" +
                          "    void method() throws IOException {}\r\n" +
                          "}"
          )
        );
    }

    @Test
    void doubledCarriageReturnBeforeLineFeed() {
        rewriteRun(
          java("" +
               "class A {\r\r\n" +
               "\t/**\r\r\n" +
               "\t * Plain text.\r\r\n" +
               "\t *\r\r\n" +
               "\t * @param a the value.\r\r\n" +
               "\t * @return the result.\r\r\n" +
               "\t */\r\r\n" +
               "\tint m(int a) { return 0; }\r\r\n" +
               "}\r\r\n",
            spec -> spec.afterRecipe(cu -> assertThat(javadocTags(cu))
              .containsExactly(Javadoc.Parameter.class, Javadoc.Return.class))
          )
        );
    }

    @Test
    void doubledCarriageReturnPlainText() {
        rewriteRun(
          java("" +
               "class A {\r\r\n" +
               "\t/**\r\r\n" +
               "\t * Line 1.\r\r\n" +
               "\t * Line 2.\r\r\n" +
               "\t */\r\r\n" +
               "\tint m() { return 0; }\r\r\n" +
               "}\r\r\n"
          )
        );
    }

    @Test
    void carriageReturnOnlyLineEndings() {
        rewriteRun(
          java("" +
               "class A {\r" +
               "    /**\r" +
               "     * Line 1.\r" +
               "     *\r" +
               "     * @param a the value.\r" +
               "     * @return the result.\r" +
               "     */\r" +
               "    int m(int a) { return 0; }\r" +
               "}\r",
            spec -> spec.afterRecipe(cu -> assertThat(javadocTags(cu))
              .containsExactly(Javadoc.Parameter.class, Javadoc.Return.class))
          )
        );
    }

    private static List<Class<?>> javadocTags(J.CompilationUnit cu) {
        J.MethodDeclaration method = (J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0);
        return method.getComments().stream()
          .filter(Javadoc.DocComment.class::isInstance)
          .flatMap(comment -> ((Javadoc.DocComment) comment).getBody().stream())
          .filter(tag -> tag instanceof Javadoc.Parameter || tag instanceof Javadoc.Return)
          .map(Object::getClass)
          .collect(toList());
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1090")
    @Test
    void paramNoDescriptionWithCRLF() {
        rewriteRun(
          java("" +
               "import org.foo;\r\n" +
               "\r\n" +
               "public class A {\r\n" +
               "    /**\r\n" +
               "     * @param arg0\r\n" +
               "     */\r\n" +
               "    void method(String arg0) {}\r\n" +
               "}"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1494")
    @Test
    void trailingWhitespaceWithLF() {
        rewriteRun(
          java("" +
                          "/**\n" +
                          " * Text followed by trailing whitespace with CRLF.\n" +
                          " * \n" +
                          " */\n" +
                          "class A {}"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3530")
    @Test
    void arrayTypeLiterals() {
        rewriteRun(
          java("" +
            "/**\n" +
            "  * Create an instance of {@link byte[]} and {@link byte[][]}\n" +
            "  */\n" +
            "class A {}"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3530")
    @MinimumJava11
    @Test
    void arrayTypeLiterals2() {
        rewriteRun(
          java("" +
            "/**\n" +
            " * <p>Values are converted to strings using {@link java.util.Arrays#compare(Comparable[], Comparable[])}.\n" +
            " */\n" +
            "class A {}"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3575")
    @Test
    void varargsMethod() {
        rewriteRun(
          java(
            """
              class A {
                  /**
                   * A dummy main method. This method is not actually called, but we'll use its Javadoc comment to test that
                   * OpenRewrite can handle references like the following: {@link A#varargsMethod(String...)}.
                   *
                   * @param args The arguments to the method.
                   */
                  public static void main(String[] args) {
                      System.out.println("Hello, world! This is my original class' main method.");
                  }
                  public static void varargsMethod(String... args) {
                      System.out.println("Hello, world! This is my original class' varargs method.");
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3575")
    @Test
    void varargsWithPrefix() {
        rewriteRun(
          java(
            """
              class A {
                  /**
                   * A dummy main method. This method is not actually called, but we'll use its Javadoc comment to test that
                   * OpenRewrite can handle references like the following: {@link A#varargsMethod( Object, String...)} }.
                   *
                   * @param args The arguments to the method.
                   */
                  public static void main(String[] args) {
                      System.out.println("Hello, world! This is my original class' main method.");
                  }
                  public static void varargsMethod(Object o, String... args) {
                      System.out.println("Hello, world! This is my original class' varargs method.");
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3575")
    @Test
    void varargsReferenceModeledAsArrayType() {
        rewriteRun(
          java(
            """
              class A {
                  /**
                   * Reference: {@link A#varargsMethod(String...)}.
                   */
                  public static void varargsMethod(String... args) {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                AtomicBoolean foundVarargs = new AtomicBoolean();
                new org.openrewrite.java.JavaIsoVisitor<Integer>() {
                    @Override
                    public J.ArrayType visitArrayType(J.ArrayType arrayType, Integer p) {
                        if (arrayType.getMarkers().findFirst(org.openrewrite.java.marker.Varargs.class).isPresent()) {
                            assertThat(((J.Identifier) arrayType.getElementType()).getSimpleName()).isEqualTo("String");
                            foundVarargs.set(true);
                        }
                        return super.visitArrayType(arrayType, p);
                    }
                }.visit(cu, 0);
                assertThat(foundVarargs).as("varargs reference should be a J.ArrayType carrying the Varargs marker").isTrue();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3575")
    @Test
    void arrayMethod() {
        rewriteRun(
          java(
            """
              class A {
                  /**
                   * A dummy main method. This method is not actually called, but we'll use its Javadoc comment to test that
                   * OpenRewrite can handle references like the following: {@link A#main(String[])}.
                   *
                   * @param args The arguments to the method.
                   */
                  public static void main(String[] args) {
                      System.out.println("Hello, world! This is my original class' main method.");
                  }
              }
              """
          )
        );
    }

    @Test
    void emptyAttributes() {
        rewriteRun(
          java(
            """
              /**
               * DEFINE TENANCY TenantB AS <TenantB OCID>
               * ENDORSE GROUP <TenantA user group name> TO {OBJECTSTORAGE_NAMESPACE_READ} IN TENANCY TenantB
               * DEFINE TENANCY TenantA AS <TenantA OCID>
               * DEFINE GROUP TenantAGroup AS <TenantA user group OCID>
               * ADMIT GROUP TenantAGroup OF TENANCY TenantA TO {OBJECTSTORAGE_NAMESPACE_READ} IN TENANCY
               */
              class Test {}
              """
          )
        );
    }

    @Test
    void trailingTab() {
        rewriteRun(
          java(
            """
              /**
               * See <a href="">here</a>\t
               */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void returnOpeningAndClosingBrace() {
        rewriteRun(
          java(
            """
              interface Test {
              	/**
              	 * {@return 42}
              	 */
              	int foo();

              	/**
              	 * {@return the {@code answer}} More text.
              	 *
              	 * @since 2.4
              	 */
              	int bar();
              }
              """
          )
        );
    }

    @Test
    void returnOpeningBraceOnly() {
        rewriteRun(
          java(
            """
              interface Test {
              	/**
              	 * {@return 42
              	 */
              	int foo();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3650")
    @Test
    void unicodeEscape() {
        rewriteRun(
          java(
            """
              interface Test {
              	/**
              	 * <p>Ř\\u00e9t\\u00FBrn:</p>
              	 *
              	 * {@code \\u0040Override
                 * public void method() {}
                 * }
              	 */
              	int foo();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5444")
    @Test
    void whitespaceInGenericTypesInJavadocTags() {
        rewriteRun(
          java(
            """
            import java.util.Optional;

            public class Foo {
                private void bar(Optional<String> b) {}

                /**
                 * This has an extra whitespace {@link #bar(Optional <String>)}
                 * This has 3 extra whitespaces {@link #bar(Optional   <String>)}
                 * This has no extra whitespace {@link #bar(Optional<String>)}
                 */
                public void foo() {}
            }
            """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5411")
    @Test
    void multilineHtmlCommentInJavadoc() {
        rewriteRun(
          java(
            """
              /**
              * First line of comment
              * <!-- comment
              *   Second line of comment
              * -->
              * <!-- another comment -->
              * Final comment line
              */
              class Test {
              }
              """
          )
        );
    }

    @Test
    void multilineHtmlCommentInBlockTag() {
        rewriteRun(
          java(
            """
              /**
              * @version 0.1
              *    <!-- xml comment nested
              *       * [someAuthor] fixed something
              *    -->
              **/
              class Test {}
              """
          )
        );
    }

    @Test
    void plainAsciiJavadocRoundTrips() {
        rewriteRun(
          java(
            """
              /**
               * This is a regular ASCII comment.
               * No changes should be made here.
               */
              public class Example {
                  /**
                   * Another regular method comment.
                   */
                  public void regularMethod() {
                  }
              }
              """
          )
        );
    }

    @Test
    void plainNonAsciiJavadocRoundTrips() {
        rewriteRun(
          java(
            """
              /**
               * Coração de leão.
               * Mañana es otro día.
               */
              public class Example {
              }
              """
          )
        );
    }

    @Test
    void htmlCommentFollowedByPlainTextInSameJavadoc() {
        rewriteRun(
          java(
            """
              /**
               * <!-- inline html comment -->
               * Following plain text on its own line.
               */
              class Test {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5443")
    @Test
    void parsingIncorrectJavadocValueReference() {
        rewriteRun(
          spec-> spec.typeValidationOptions(TypeValidation.all().identifiers(false)),
          // language=java
          java(
            """
            public class Foo {
                private static final String BAR = "bar";

                /**
                This is an incorrect reference {@value BAR}
                */
                public void foo() {}
            }
            """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5443")
    @Test
    void parsingIncorrectJavadocValueReference2() {
        rewriteRun(
          spec-> spec.typeValidationOptions(TypeValidation.all().identifiers(false)),
          // language=java
          java(
            """
            public class Foo {
                /**
                 * The {@value DEFAULT_TABLE_NAME} default name for the locks table in the DynamoDB.
                 */
                public static final String DEFAULT_TABLE_NAME = "SpringIntegrationLockRegistry";
            }
            """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5196")
    @Test
    void unclosedBraceOnLink() {
        rewriteRun(
          java(
            """
              class Test {
                 /**
                  * {@link int
                  * Some other text.
                  * See {@link java.lang.String}
                  * @param arg description
                  */
                  void method(String arg) {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3650")
    @Test
    void badlyClosedXmlTags() {
        rewriteRun(
          java(
            """
            /**
             * <!--Optional:->
             * <urn:portalId>?</urn:portalId-->
             */
            class Test { }
            """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3650")
    @Test
    void spaceStarAfterStartOfJavaDoc() {
        rewriteRun(
          java(
            """
            /** *
             * @author x
             */
            class Test { }
            """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6168")
    @Test
    void malformedQualifiedNamesInJavadoc() {
        rewriteRun(
          // The parser should be able to parse malformed qualified names without issues
          java(
            """
              public class Test {
                  /**
                   * @see Test#methodC(java.lang .String)
                   */
                  public void methodA() {

                  }

                  /**
                   * @see Test#methodC(java.lang
                   *     .String)
                   */
                  public void methodB(String aString) {

                  }


                  public void methodC(String aString) {

                  }
              }
              """
          )
        );
    }

    @Test
    void redundantSpacing() {
        rewriteRun(
          java(
            """
            /**
            * <p>Some text.
            *\s
            * <p>More text.
            */
            class SomeClass {}
            """
          )
        );
    }

    @Test
    void linkToMissingClassWithUnreadableClasspathJar(@TempDir Path dir) throws IOException {
        // Each classpath package listing throws CompletionFailure once. Entering A fails on package a,
        // and the parser only reports that. B then enters normally, and its link is the first lookup of
        // package missing.
        Path unreadable = Files.write(dir.resolve("unreadable.jar"), "not a zip archive".getBytes(UTF_8));
        List<SourceFile> parsed = JavaParser.fromJavaVersion()
          .classpath(singletonList(unreadable))
          .build()
          .parse(new InMemoryExecutionContext(), """
            package a;
            class A {}
            """, """
            package a;
            /**
             * {@link missing.Missing#isBetween(java.util.Date, java.util.Date)}
             */
            class B {}
            """)
          .collect(toList());
        assertThat(parsed).hasSize(2).allMatch(J.CompilationUnit.class::isInstance);
    }

    @Issue("https://github.com/openrewrite/rewrite-migrate-java/pull/1438")
    @Test
    void multiVariableFieldDeclaration() {
        rewriteRun(
          java(
            """
              class Test {
                  /** Dangling. */
                  /** Documents both {@link String fields}. */
                  private String a, b;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.VariableDeclarations field = (J.VariableDeclarations) cu.getClasses().get(0).getBody().getStatements().get(0);
                assertThat(field.getVariables()).hasSize(2);
                List<Comment> comments = field.getPrefix().getComments();
                assertThat(comments).hasSize(2);
                assertThat(comments.get(0)).isInstanceOf(TextComment.class);
                assertThat(comments.get(1)).isInstanceOf(Javadoc.DocComment.class);
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9731")
    @Test
    void tabAfterMargin() {
        rewriteRun(
          java(
            """
              /**
               *  a
               * \tb
               */
              class Test {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9731")
    @Test
    void tabsAfterMarginAcrossLines() {
        rewriteRun(
          java(
            """
              /**
               *  every link is connected to one of following entities: file, folder,
               *  user or enterprise. Depending on the type of the entity, we use a different entity
               * \tNote: 'file' and 'folder' are mapped via an aliased 'item' entity
               * \trelationship. The enterprise entity is not sharded.
               */
              enum LinkType {
                  FILE
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9731")
    @Test
    void tabMarginsAndTags() {
        rewriteRun(
          java(
            """
              /**
               *\ta
               *\t\tb
               * \t@param x y
               */
              class Test {}
              """
          )
        );
    }

    @Test
    void tabAfterMarginBeforeHtmlElement() {
        rewriteRun(
          java(
            """
              /**
               * States: <br>
               * <ol>
               * \t<li> 1. Pending read
               *  <li> 2. Header assembled
               * </ol>
               * <ul>
               * \t<li><b>100:</b> Local storage</li>
               * </ul>
               * @author Someone
               */
              class Test {}
              """
          )
        );
    }

    @Test
    void nonBreakingSpaceAfterMargin() {
        rewriteRun(
          java(
            """
              /**
               *  a
               * \u00A0b
               */
              class Test {}
              """
          )
        );
    }

    @Test
    void tabAfterMarginOnLaterLine() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Text.
                   * \tmore
                   */
                  void m() {
                  }
              }
              """
          )
        );
    }

    @Test
    void tabsAfterMarginBeforeHtml() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Text.
                   * \t\t<b>bold</b>
                   */
                  void m() {
                  }
              }
              """
          )
        );
    }

    @Test
    void tabAfterMarginOnPreCodeLine() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Text.
                   * <pre><code>
                   * \tcode
                   * </code></pre>
                   */
                  void m() {
                  }
              }
              """
          )
        );
    }

    @Test
    void unicodeEscapeAfterMarginOnPreCodeLine() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Text.
                   * <pre><code>
                   * \\u0041bc
                   * </code></pre>
                   */
                  void m() {
                  }
              }
              """
          )
        );
    }

    @Test
    void tabAfterMarginInMultiLineInlineCode() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Text {@code a
                   * \tb}
                   */
                  void m() {
                  }
              }
              """
          )
        );
    }

    @Test
    void tabAfterMarginInParamContinuation() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Text.
                   * @param x desc
                   * \tmore
                   */
                  void m(int x) {
                  }
              }
              """
          )
        );
    }

    @Test
    void tabAfterMarginBelowWhitespaceOnlyLine() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Text.
                   * \t
                   * \tmore
                   */
                  void m() {
                  }
              }
              """
          )
        );
    }

    @Test
    void tabAfterMarginOnLaterLineWithoutLeadingAsterisk() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                     Text.
                     \tmore
                   */
                  void m() {
                  }
              }
              """
          )
        );
    }

    @Test
    void tabAfterMarginOnLaterLineWithCrlf() {
        rewriteRun(
          java("" +
               "class Test {\r\n" +
               "    /**\r\n" +
               "     * Text.\r\n" +
               "     * \tmore\r\n" +
               "     */\r\n" +
               "    void m() {\r\n" +
               "    }\r\n" +
               "}\r\n"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5855")
    @Nested
    class GenericWildcard {
        @Test
        void wildcardInJavadocLink() {
            rewriteRun(
              java(
                """
                  import java.util.List;

                  class Test {
                      /**
                       * {@link List<?>}
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Test
        void wildcardExtendsInJavadocLink() {
            rewriteRun(
              java(
                """
                  import java.util.List;

                  class Test {
                      /**
                       * {@link List<? extends Number>}
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Test
        void wildcardSuperInJavadocLink() {
            rewriteRun(
              java(
                """
                  import java.util.List;

                  class Test {
                      /**
                       * {@link List<? super Integer>}
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Test
        void nestedWildcardsInJavadocLink() {
            rewriteRun(
              java(
                """
                  import java.util.Map;
                  import java.util.List;

                  class Test {
                      /**
                       * {@link Map<String, List<? extends Number>>}
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Test
        void wildcardInMethodParameterJavadocLink() {
            rewriteRun(
              java(
                """
                  import java.util.List;

                  class Test {
                      /**
                       * {@link #process(List)}
                       */
                      void method() {}

                      void process(List<?> items) {}
                  }
                  """
              )
            );
        }

        @Test
        void wildcardWithSpacesInJavadocLink() {
            rewriteRun(
              java(
                """
                  import java.util.List;

                  class Test {
                      /**
                       * {@link List< ? >}
                       * {@link List< ? extends Number >}
                       */
                      void method() {}
                  }
                  """
              )
            );
        }
    }

    // Snippet tests based on https://docs.oracle.com/en/java/javase/21/javadoc/snippets.html
    @Nested
    class Snippet {
        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippet() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * This is a snippet:
                       * {@snippet :
                       *   int x = 1;
                       *   int y = 2;
                       *   System.out.println(x + y);
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetWithLanguageAttribute() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * Properties snippet:
                       * {@snippet lang=properties :
                       *   server.port=8080
                       *   server.host=localhost
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetWithIdAttribute() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * Snippet with ID:
                       * {@snippet id="example-1" :
                       *   String greeting = "Hello, World!";
                       *   System.out.println(greeting);
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetEmpty() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * Empty snippet:
                       * {@snippet :
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetWithMarkupComments() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * Snippet with markup:
                       * {@snippet :
                       *   public static void main(String[] args) {
                       *       System.out.println("Hello!");  // @highlight substring="Hello"
                       *       var text = "placeholder";      // @replace substring="placeholder" replacement="..."
                       *       List<String> list = null;      // @link substring="List" target="java.util.List"
                       *   }
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetMultipleAttributes() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * External snippet reference:
                       * {@snippet class="com.example.HelloWorld" region="main"}
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetWithFileAttribute() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * File snippet:
                       * {@snippet file="example.properties" region="database"}
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetWithIndentation() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * Nested code:
                       * {@snippet :
                       *   class Inner {
                       *       void method() {
                       *           if (true) {
                       *               System.out.println("nested");
                       *           }
                       *       }
                       *   }
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetWithSpecialCharacters() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * Special characters:
                       * {@snippet :
                       *   String regex = "\\\\d+";  // Backslashes
                       *   char quote = '"';         // Double quote
                       *   String path = "C:\\\\temp"; // Windows path
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetWithBraces() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * Balanced braces:
                       * {@snippet :
                       *   Map<String, List<Integer>> map = new HashMap<>() {{
                       *       put("numbers", Arrays.asList(1, 2, 3));
                       *   }};
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetNoColonAfterTag() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * External snippet without colon:
                       * {@snippet class="Example"}
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetWithWhitespaceBeforeColon() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * Snippet with space before colon:
                       * {@snippet   :
                       *   // Code here
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/5825")
        @Test
        void snippetMixedAttributesAndContent() {
            rewriteRun(
              java(
                """
                  class Test {
                      /**
                       * Hybrid snippet:
                       * {@snippet lang=java id="hybrid-example" :
                       *   public void hybridMethod() {
                       *       // This combines attributes and inline content
                       *   }
                       * }
                       */
                      void method() {}
                  }
                  """
              )
            );
        }
    }

    @Nested
    @MinimumJava25
    class MarkdownDocComment {
        @Test
        void tripleSlashTabAfterMarginOnLaterLine() {
            rewriteRun(
              java(
                """
                  class Test {
                      /// Text.
                      /// \tmore
                      void m() {
                      }
                  }
                  """
              )
            );
        }

        @Test
        void tripleSlashTabInFencedCodeBlock() {
            rewriteRun(
              java(
                """
                  class Test {
                      /// Text.
                      /// ```
                      /// \tcode
                      /// ```
                      void m() {
                      }
                  }
                  """
              )
            );
        }

        @Test
        void tripleSlashDoubledCarriageReturnBeforeLineFeed() {
            rewriteRun(
              java("" +
                   "class A {\r\r\n" +
                   "    /// Line 1.\r\r\n" +
                   "    ///\r\r\n" +
                   "    /// @param a the value.\r\r\n" +
                   "    /// @return the result.\r\r\n" +
                   "    int m(int a) { return 0; }\r\r\n" +
                   "}\r\r\n"
              )
            );
        }

        @Test
        void tripleSlashRoundTrip() {
            rewriteRun(
              java(
                """
                  /// A simple doc comment.
                  class Test {}
                  """
              )
            );
        }

        @Test
        void tripleSlashMultiLine() {
            rewriteRun(
              java(
                """
                  /// First line.
                  /// Second line.
                  /// Third line.
                  class Test {}
                  """
              )
            );
        }

        @Test
        void tripleSlashParsedAsDocComment() {
            rewriteRun(
              java(
                """
                  /// A simple doc comment.
                  class Test {}
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var comments = cu.getClasses().get(0).getPrefix().getComments();
                    assertThat(comments).hasSize(1);
                    assertThat(comments.get(0)).isInstanceOf(Javadoc.DocComment.class);
                })
              )
            );
        }

        @Test
        void multiLineTripleSlashMergedIntoSingleDocComment() {
            rewriteRun(
              java(
                """
                  /// First line.
                  /// Second line.
                  class Test {}
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var comments = cu.getClasses().get(0).getPrefix().getComments();
                    assertThat(comments).hasSize(1);
                    assertThat(comments.get(0)).isInstanceOf(Javadoc.DocComment.class);
                })
              )
            );
        }

        @Test
        void tripleSlashWithParam() {
            rewriteRun(
              java(
                """
                  class Test {
                      /// Returns the sum.
                      /// @param a first number
                      /// @param b second number
                      /// @return the sum
                      int add(int a, int b) { return a + b; }
                  }
                  """
              )
            );
        }

        @Test
        void tripleSlashWithLink() {
            rewriteRun(
              java(
                """
                  import java.util.List;
                  /// See {@link List} for details.
                  class Test {}
                  """
              )
            );
        }

        @Test
        void tripleSlashWithMarkdownCodeBlock() {
            rewriteRun(
              java(
                """
                  import java.util.List;
                  import java.util.ArrayList;
                  /// Example:
                  /// ```java
                  /// List<String> items = new ArrayList<>();
                  /// ```
                  class Test {
                      List<String> field;
                  }
                  """
              )
            );
        }

        @Test
        void orderImportsKeepsTripleSlashMarginOnFirstClass() {
            rewriteRun(
              spec -> spec.recipe(new OrderImports(false, null)),
              java(
                """
                  import java.util.Set;
                  import java.util.List;

                  /// Holds a list and a set,
                  /// for comparison.
                  class Test {
                      List<String> list;
                      Set<String> set;
                  }
                  """,
                """
                  import java.util.List;
                  import java.util.Set;

                  /// Holds a list and a set,
                  /// for comparison.
                  class Test {
                      List<String> list;
                      Set<String> set;
                  }
                  """
              )
            );
        }

        @Test
        void autoFormatIndentsTripleSlashLinesWithTheFirst() {
            rewriteRun(
              spec -> spec.recipe(new AutoFormat(null)),
              java(
                """
                  class Test {
                    /// Does something,
                    ///
                    /// and returns.
                    void m() {
                    }
                  }
                  """,
                """
                  class Test {
                      /// Does something,
                      ///
                      /// and returns.
                      void m() {
                      }
                  }
                  """
              )
            );
        }

        @Test
        void changeTypeInTripleSlashLink() {
            rewriteRun(
              spec -> spec.recipe(new ChangeType("java.util.List", "java.util.Collection", null)),
              java(
                """
                  import java.util.List;

                  /// See {@link List} for details.
                  class Test {
                      List<String> field;
                  }
                  """,
                """
                  import java.util.Collection;

                  /// See {@link Collection} for details.
                  class Test {
                      Collection<String> field;
                  }
                  """
              )
            );
        }

        @Test
        void changeTypeIgnoresMarkdownCodeBlock() {
            rewriteRun(
              spec -> spec.recipe(new ChangeType("java.util.List", "java.util.Collection", null)),
              java(
                """
                  import java.util.List;
                  import java.util.ArrayList;

                  /// Example:
                  /// ```java
                  /// List<String> items = new ArrayList<>();
                  /// ```
                  /// See {@link List}.
                  class Test {
                      List<String> field;
                  }
                  """,
                """
                  import java.util.ArrayList;
                  import java.util.Collection;

                  /// Example:
                  /// ```java
                  /// List<String> items = new ArrayList<>();
                  /// ```
                  /// See {@link Collection}.
                  class Test {
                      Collection<String> field;
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/7554")
        @Test
        void twoTripleSlashBlocksSeparatedByBlankLine() {
            rewriteRun(
              java(
                """
                  /// First doc-comment block.

                  /// Second doc-comment block.
                  class Test {}
                  """
              )
            );
        }

        @Test
        void tripleSlashEndingInBackslash() {
            rewriteRun(
              java(
                """
                  /// Trailing backslash \\
                  class Test {}
                  """
              )
            );
        }

        @Test
        void bannerCommentEndingInBackslashes() {
            rewriteRun(
              java(
                """
                  class Test {
                  \t////Section\\\\\\\\
                  \tvoid first() {}

                  \t///////////Section\\\\\\\\\\\\\\
                  \tvoid second() {}
                  }
                  """
              )
            );
        }

        @Test
        void tripleSlashWithNonEscapingBackslash() {
            rewriteRun(
              java(
                """
                  ///a\\b
                  class Test {}
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/10365")
        @Test
        void tripleSlashWithAnchorReferences() {
            rewriteRun(
              java(
                """
                  /// See {@link String##anchor} and {@link ##local anchor}.
                  /// See {@linkplain java.util.Formatter##syntax format specifiers}.
                  class Test {}
                  """
              )
            );
        }
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9877")
    @Test
    void aMarginStarOnTheOpeningLine() {
        rewriteRun(
          java(
            """
              class C {
                /**   * Get x
                 * @return x
                 **/  int x() { return 1; }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9877")
    @Test
    void withAClosingLine() {
        rewriteRun(
          java(
            """
              class C {
                /**   * Get x
                 */
                int x() { return 1; }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9877")
    @Test
    void twoStars() {
        rewriteRun(
          java(
            """
              class C {
                /**  ** Get x
                 */
                int x() { return 1; }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9877")
    @Test
    void oneLineParsesAlready() {
        rewriteRun(
          java(
            """
              class C {
                /** * Get x */
                int x() { return 1; }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9877")
    @Test
    void noMarginParsesAlready() {
        rewriteRun(
          java(
            """
              class C {
                /** Get x
                 */
                int x() { return 1; }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9877")
    @Test
    void parsesAlready() {
        rewriteRun(
          java(
            """
              class C {
                /*** Get x
                 */
                int x() { return 1; }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9877")
    @Test
    void aStarInTheText() {
        rewriteRun(
          java(
            """
              class C {
                /** a * b
                 */
                int x() { return 1; }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/10365")
    @ParameterizedTest
    @ValueSource(strings = {
      "See {@link String##anchor}.",
      "See {@link ##local anchor}.",
      "See {@linkplain java.util.Formatter##syntax format specifiers}.",
      "See {@link String#length()}, {@link String##anchor}, and {@link Integer#MAX_VALUE}.",
      "{@link ##my-anchor}",
      "{@link String##a(b)}",
      "See {@link ##x(y) label} and more.",
      "@see String##anchor",
      "@see ##local",
      "{@link String##my-anchor\n *   a multiline label} and {@link String}",
      "{@link String##a(int,\n *     int) label}"
    })
    void anchorReferences(String reference) {
        rewriteRun(java(String.format("/**\n * %s\n */\nclass Test {}", reference)));
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/10365")
    @Test
    void seeAnchorReference() {
        rewriteRun(
          java(
            "/** @see String##anchor */ class Test {}",
            spec -> spec.afterRecipe(cu -> {
                Javadoc.DocComment doc = (Javadoc.DocComment) cu.getClasses().get(0).getComments().get(0);
                Javadoc.See see = doc.getBody().stream().filter(Javadoc.See.class::isInstance)
                  .map(Javadoc.See.class::cast).findFirst().orElseThrow(AssertionError::new);
                J.MemberReference ref = (J.MemberReference) see.getTreeReference().getTree();
                assertThat(ref.getReference().getSimpleName()).isEqualTo("#anchor");
                assertThat(TypeUtils.isOfClassType(ref.getContaining().getType(), "java.lang.String")).isTrue();
                assertThat(ref.getMethodType()).isNull();
                assertThat(ref.getVariableType()).isNull();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/10365")
    @Test
    void localAnchorReference() {
        rewriteRun(
          java(
            "/** See {@link ##local anchor}. */ class Test {}",
            spec -> spec.afterRecipe(cu -> {
                Javadoc.DocComment doc = (Javadoc.DocComment) cu.getClasses().get(0).getComments().get(0);
                Javadoc.Link link = doc.getBody().stream().filter(Javadoc.Link.class::isInstance)
                  .map(Javadoc.Link.class::cast).findFirst().orElseThrow(AssertionError::new);
                J.MemberReference ref = (J.MemberReference) link.getTreeReference().getTree();
                assertThat(((J.Identifier) ref.getContaining()).getSimpleName()).isEmpty();
                assertThat(TypeUtils.isOfClassType(ref.getContaining().getType(), "Test")).isTrue();
                assertThat(ref.getReference().getSimpleName()).isEqualTo("#local");
                assertThat(ref.getMethodType()).isNull();
                assertThat(ref.getVariableType()).isNull();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/10365")
    @Test
    void changeTypeInAnchorReference() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.List", "java.util.Collection", null)),
          java(
            """
              import java.util.List;

              /**
               * See {@link List##anchor} and {@link java.util.List##anchor}.
               */
              class Test {
                  List<String> field;
              }
              """,
            """
              import java.util.Collection;

              /**
               * See {@link Collection##anchor} and {@link java.util.Collection##anchor}.
               */
              class Test {
                  Collection<String> field;
              }
              """
          )
        );
    }

    @Test
    void inlineReturnWithoutClosingBrace() {
        rewriteRun(
          java(
            """
              interface Test {
                  /**
                   * {@return the answer
                   *
                   */
                  int foo();
              }
              """
          )
        );
    }

    @Test
    void serialFieldWithType() {
        rewriteRun(
          // The name of a serial field has no type.
          spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false)),
          java(
            """
              import java.io.ObjectStreamField;

              class Test implements java.io.Serializable {
                  /**
                   * Persistent fields.
                   *
                   * @serialField  value String
                   *        The text, see {@link String#length()}.
                   * @serialField count int
                   */
                  private static final ObjectStreamField[] serialPersistentFields = {};
              }
              """
          )
        );
    }

    @Test
    void inlineTagsWithoutTreeTypeOfTheirOwn() {
        rewriteRun(
          java(
            """
              /**
               * Reads {@systemProperty user.home} and {@value %04d Integer#MAX_VALUE}.
               *
               * @spec https://example.com/spec.html The specification
               * @since 1
               */
              class Test {
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Javadoc.DocComment doc = (Javadoc.DocComment) cu.getClasses().get(0).getComments().get(0);
                assertThat(doc.getBody()).filteredOn(Javadoc.UnknownInline.class::isInstance)
                  .singleElement()
                  .satisfies(j -> assertThat(((Javadoc.UnknownInline) j).getName()).isEqualTo("systemProperty"));
                assertThat(doc.getBody()).hasAtLeastOneElementOfType(Javadoc.InlinedValue.class);
                assertThat(doc.getBody()).hasAtLeastOneElementOfType(Javadoc.Since.class);
            })
          )
        );
    }

    @Test
    void escapedAtSigns() {
        rewriteRun(
          java(
            """
              /**
               * @@author is text, and so is {@@code x}.
               * @@ -2269,7 +2269,7 @@
               * Done.
               *
               * @author me
               */
              class Test {
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Javadoc.DocComment doc = (Javadoc.DocComment) cu.getClasses().get(0).getComments().get(0);
                assertThat(doc.getBody()).filteredOn(Javadoc.Author.class::isInstance).hasSize(1);
                assertThat(doc.getBody()).noneMatch(Javadoc.Literal.class::isInstance);
            })
          )
        );
    }

    @Test
    void surplusClosingBrace() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * Defaults to {@code false}}.
                   *
                   * @param a {@link String}} text
                   * @since 1
                   */
                  void m(int a) {
                  }
              }
              """
          )
        );
    }

    @Test
    void unicodeEscapesInTagsAndMarkup() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * <td title="\\u0041">'\\u0020'</td> <code>'\\u005ct'</code> {@code \\u0000} to
                   *    \\u007f, &#92;u0041 {@link String \\u00e4}
                   *
                   * @param \\u00e4b the \\u00fc name
                   * @see "\\u00dcber"
                   */
                  void m(int a) {
                  }
              }
              """
          )
        );
    }

    @Test
    void malformedTagKeepsFollowingTags() {
        rewriteRun(
          java(
            """
              class Test {
                  /**
                   * {@link String#foo(} and {@value String#a b} and {@ x} and a < b & c
                   *
                   * @param
                   * @throws 42 why
                   * @see nothing "like" {@code this}
                   * @inheritDoc {@link String}
                   * @since 1
                   */
                  void m() {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Javadoc.DocComment doc = (Javadoc.DocComment) cu.getClasses().get(0).getBody().getStatements().get(0).getComments().get(0);
                assertThat(doc.getBody()).hasAtLeastOneElementOfType(Javadoc.Link.class);
                assertThat(doc.getBody()).hasAtLeastOneElementOfType(Javadoc.Since.class);
            })
          )
        );
    }

    @MinimumJava25
    @Test
    void tagsInMarkdownCodeAreText() {
        rewriteRun(
          java(
            """
              /// Write `{@code x}` or ``a ` {@code y}``, unlike {@code z} and a lone ` {@code z}.
              ///
              /// ```
              /// {@code x}
              /// @Override
              /// ```
              ///
              /// @since 1
              class Test {
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Javadoc.DocComment doc = (Javadoc.DocComment) cu.getClasses().get(0).getComments().get(0);
                assertThat(doc.getBody()).filteredOn(Javadoc.Literal.class::isInstance).hasSize(2);
                assertThat(doc.getBody()).noneMatch(Javadoc.UnknownBlock.class::isInstance);
                assertThat(doc.getBody()).hasAtLeastOneElementOfType(Javadoc.Since.class);
            })
          )
        );
    }

    @Test
    void memberOfGenericInheritedOrOuterClass() {
        rewriteRun(
          java(
            """
              interface Source<T> {
                  T read(T t);
              }

              interface BufferedSource<T> extends Source<T> {
              }

              class Base<T> {
                  T value;

                  void reset(T t) {
                  }
              }

              /**
               * {@link #own()} {@link #field} {@link #value} {@link #reset(Object)} {@link #read(Object)}
               */
              abstract class Test<T> extends Base<T> implements BufferedSource<T> {
                  int field;

                  void own() {
                  }

                  class Inner {
                      /**
                       * {@link #own()} {@link #field} {@link #reset} {@link #value}
                       */
                      void value() {
                      }
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<String> members = new ArrayList<>();
                new JavaVisitor<Integer>() {
                    @Override
                    public Space visitSpace(Space space, Space.Location loc, Integer p) {
                        for (Comment comment : space.getComments()) {
                            for (Javadoc javadoc : ((Javadoc.DocComment) comment).getBody()) {
                                if (javadoc instanceof Javadoc.Link) {
                                    J tree = ((Javadoc.Link) javadoc).getTreeReference().getTree();
                                    JavaType.Method method = tree instanceof J.MethodInvocation ?
                                      ((J.MethodInvocation) tree).getMethodType() : ((J.MemberReference) tree).getMethodType();
                                    JavaType.Variable field = tree instanceof J.MemberReference ?
                                      ((J.MemberReference) tree).getVariableType() : null;
                                    members.add(method != null ?
                                      String.join(".", method.getDeclaringType().getClassName(), method.getName()) :
                                      String.join(".", TypeUtils.asFullyQualified(field.getOwner()).getClassName(), field.getName()));
                                }
                            }
                        }
                        return space;
                    }
                }.visit(cu, 0);
                assertThat(members).containsExactly(
                  "Test.own", "Test.field", "Base.value", "Base.reset", "Source.read",
                  "Test.own", "Test.field", "Base.reset", "Test.Inner.value");
            })
          )
        );
    }

    @Test
    void methodParametersInSecondDeclarationOfClass() {
        @Language("java")
        String source = """
          class Test {
              /**
               * {@link java.lang.String#valueOf(int)}
               */
              int field;
          }
          """;
        rewriteRun(
          // javac attributes only the first declaration.
          spec -> spec.typeValidationOptions(TypeValidation.none()),
          java(source, spec -> spec.path("one/Test.java")),
          java(source, spec -> spec.path("two/Test.java"))
        );
    }

    @Test
    void annotatedTypeInReference() {
        rewriteRun(
          java(
            """
              import java.util.List;

              /**
               * {@link List<@Deprecated String>}
               *
               * @see List<@Deprecated String>
               */
              class Test {
              }
              """
          )
        );
    }

    @MinimumJava25
    @Test
    void changeTypeInMarkdownLinks() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.List", "java.util.Collection", null)),
          java(
            """
              import java.util.List;

              /// See [List], [the `size()`
              /// of a list][List#size()], [java.util.List#toArray(Object\\[\\])], [List##anchor] and [List#missing].
              ///
              /// @see List
              class Test {
                  List<String> field;
              }
              """,
            """
              import java.util.Collection;

              /// See [Collection], [the `size()`
              /// of a list][Collection#size()], [java.util.Collection#toArray(Object\\[\\])], [Collection##anchor] and [Collection#missing].
              ///
              /// @see Collection
              class Test {
                  Collection<String> field;
              }
              """
          )
        );
    }

    @MinimumJava25
    @Test
    void markdownLinkToOwnMember() {
        rewriteRun(
          java(
            """
              /// Calls [the other one][#copy(int\\[\\])].
              class Test {
                  void copy(int[] a) {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Javadoc.DocComment doc = (Javadoc.DocComment) cu.getClasses().get(0).getComments().get(0);
                assertThat(doc.getBody()).filteredOn(Javadoc.Link.class::isInstance)
                  .singleElement()
                  .satisfies(j -> {
                      Javadoc.Link link = (Javadoc.Link) j;
                      assertThat(link.getLabel()).singleElement()
                        .satisfies(label -> assertThat(((Javadoc.Text) label).getText()).isEqualTo("the other one"));
                      assertThat(((J.MethodInvocation) link.getTreeReference().getTree()).getMethodType()).isNotNull();
                  });
            })
          )
        );
    }

    @MinimumJava25
    @Test
    void changeTypeInCollapsedAndOwnMemberMarkdownLinks() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.List", "java.util.Collection", null)),
          java(
            """
              import java.util.List;

              /// See [List][] and [#copy(List)].
              class Test {
                  void copy(List<String> a) {
                  }
              }
              """,
            """
              import java.util.Collection;

              /// See [Collection][] and [#copy(Collection)].
              class Test {
                  void copy(Collection<String> a) {
                  }
              }
              """
          )
        );
    }

    @MinimumJava25
    @Test
    void autoFormatIndentsMarkdownLabel() {
        rewriteRun(
          spec -> spec.recipe(new AutoFormat(null)),
          java(
            """
              import java.util.List;

              class Test {
                /// See [the list
                /// of things][List].
                List<String> field;
              }
              """,
            """
              import java.util.List;

              class Test {
                  /// See [the list
                  /// of things][List].
                  List<String> field;
              }
              """
          )
        );
    }

    @MinimumJava25
    @Test
    void markdownLabelEndsWithItsBlock() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.List", "java.util.Collection", null)),
          java(
            """
              import java.util.List;

              /// {@summary From [0} to n][List].
              ///
              /// A [label\\
              ///
              /// split][List] and [one
              /// ~~~
              /// x][List]
              /// ~~~
              ///
              /// @see List
              class Test {
                  List<String> field;
              }
              """,
            """
              import java.util.Collection;

              /// {@summary From [0} to n][Collection].
              ///
              /// A [label\\
              ///
              /// split][Collection] and [one
              /// ~~~
              /// x][List]
              /// ~~~
              ///
              /// @see Collection
              class Test {
                  Collection<String> field;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Javadoc.DocComment doc = (Javadoc.DocComment) cu.getClasses().get(0).getComments().get(0);
                assertThat(doc.getBody()).noneMatch(Javadoc.Erroneous.class::isInstance);
                assertThat(doc.getBody()).filteredOn(Javadoc.Link.class::isInstance)
                  .hasSize(2)
                  .allSatisfy(link -> assertThat(((Javadoc.Link) link).getLabel()).isEmpty());
            })
          )
        );
    }

    @MinimumJava25
    @Test
    void changeTypeInMarkdownLinkToArrayAndInsideLabel() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.List", "java.util.Collection", null)),
          java(
            """
              import java.util.List;

              /// See [List\\[\\]] and [the [List] type][String].
              class Test {
                  List<String> field;
              }
              """,
            """
              import java.util.Collection;

              /// See [Collection\\[\\]] and [the [Collection] type][String].
              class Test {
                  Collection<String> field;
              }
              """
          )
        );
    }

    @MinimumJava25
    @Test
    void markdownLinkDefinitionTakesPrecedenceOverType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.List", "java.util.Collection", null)),
          java(
            """
              import java.util.List;

              /// See [List] and [java.util.List].
              ///
              /// [list]: https://example.com/list "Lists"
              ///
              /// [java.util.List]:
              /// ~~~
              /// code
              /// ~~~
              class Test {
                  List<String> field;
              }
              """,
            """
              import java.util.Collection;

              /// See [List] and [java.util.Collection].
              ///
              /// [list]: https://example.com/list "Lists"
              ///
              /// [java.util.Collection]:
              /// ~~~
              /// code
              /// ~~~
              class Test {
                  Collection<String> field;
              }
              """
          )
        );
    }

    @MinimumJava25
    @Test
    void changeTypeToPrimitiveInMarkdownLinks() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.lang.Integer", "int", null))
            // The parser makes a J.Identifier of a primitive type in a reference, and text of `[int]`.
            .recipeQualityValidation(RecipeQualityValidation.builder().parserShapedTrees(false).build()),
          java(
            """
              /// See [Integer] and [String#valueOf(Integer)].
              class Test {
              }
              """,
            """
              /// See [int] and [String#valueOf(int)].
              class Test {
              }
              """
          )
        );
    }

    @MinimumJava25
    @Test
    void markdownBracketsThatAreNotReferences() {
        rewriteRun(
          java(
            """
              /// [Note] that a[0], [x], [#1], [#missing], [text][Missing], [], [String and
              ///
              /// String], [String](https://example.com), \\[String], `[String]` and {@code [String]} are text,
              /// as are [@Deprecated String], [java.util.List<@Deprecated String>] and [String##a\\[0\\]].
              class Test {
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Javadoc.DocComment doc = (Javadoc.DocComment) cu.getClasses().get(0).getComments().get(0);
                assertThat(doc.getBody()).noneMatch(Javadoc.Link.class::isInstance);
            })
          )
        );
    }
}
