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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.Issue;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.marker.CommentDelimiters;
import org.openrewrite.test.RewriteTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class CommentTest implements RewriteTest {

    @Test
    void backToBackMultilineComments() {
        rewriteRun(
          java(
            """
              class Test {
                  /*
                      Comment 1
                  *//*
                      Comment 2
                  */
              }
              """
          )
        );
    }

    @Test
    void multilineNestedInsideSingleLine() {
        rewriteRun(
          java(
            """
              class Test {// /*
              }
              """
          )
        );
    }

    @Test
    void multilineOpenerInsideSingleLineCommentBeforeMethodModifier() {
        rewriteRun(
          java(
            """
              class Test {
                  @Deprecated  //*not a block comment
                  public String value() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void multilineOpenerInsideSingleLineCommentBeforeMultipleModifiers() {
        rewriteRun(
          java(
            """
              class Test {
                  @Deprecated  //*not a block comment
                  public static String value() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void multilineOpenerLaterInSingleLineCommentBeforeFieldModifier() {
        rewriteRun(
          java(
            """
              class Test {
                  @Deprecated  //see /*.java
                  public int value = 1;
              }
              """
          )
        );
    }

    @Test
    void slashImmediatelyAfterMultilineOpenerBeforeModifier() {
        rewriteRun(
          java(
            """
              class Test {
                  @Deprecated /*/ not the end of the comment */ public String value() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void singleLineOpenerInsideMultilineCommentBeforeModifiers() {
        rewriteRun(
          java(
            """
              class Test {
                  @Deprecated /* // */ public static String value() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4995")
    @Test
    void trailingComment() {
        rewriteRun(
          java(
            """
              abstract class Test {
                void alert(String msg) /*-{ $wnd.alert(msg); }-*/;
              }
              """
          )
        );
    }

    @Test
    void commentAsLastLine() {
        rewriteRun(
          java(
            """
            class A {
            }
            //
            """
          )
        );
    }

    @Test
    void singleLineCommentEndsAtCarriageReturn() {
        rewriteRun(
          java(
            "class Test { // one\r int a // two\r = 1; }"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/5090")
    @Test
    void multiLineCommentWithUrl() {
        rewriteRun(
          java(
            """
              package hello;
              public class Test {
                public static void test() {
                  /*addItem("Site A", "https://hello.com/A");*/
                }
              }
              """
          )
        );
    }

    /**
     * Java reads unicode escapes before it looks for comments (JLS 3.3), so the code after such an end is code.
     */
    @ParameterizedTest
    @ValueSource(strings = {
      "/* a \\u002a\\u002f",
      "/* a *\\u002f",
      "/* a \\u002a/",
      "/* a \\uu002A\\uuu002F",
      "/*\\u002a\\u002f",
      "/** a \\u002a\\u002f",
      "/***\\u002f",
      "\\u002f* a */",
      "/\\u002a a */",
      "\\u002f\\u002a a \\u002a\\u002f",
      "/* \\\\u002a\\u002f \\u002a/",
      "// a \\u000a",
      "// a \\u000d",
      "// a \\u000d\\u000a",
      "\\u002f\\u002f a \\u000a",
      "\\u002f/ a\n"
    })
    void codeAfterEscapedEndOfComment(String comment) {
        rewriteRun(
          java(
            """
              class Test {
                  COMMENT int a = 1; /* b */ int b = 2;
                  void test() {
                      a = b(COMMENT a); a = 3; /* b */ a = b(a);
                  }
                  int b(int i) {
                      return i;
                  }
              }
              """.replace("COMMENT", comment),
            spec -> spec.afterRecipe(cu -> {
                List<Statement> members = cu.getClasses().get(0).getBody().getStatements();
                assertThat(members).hasSize(4);
                assertThat(members.get(0).getComments()).hasSize(1);
                assertThat(((J.MethodDeclaration) members.get(2)).getBody().getStatements()).hasSize(3);
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public Space visitSpace(Space space, Space.Location loc, Integer p) {
                        assertThat(space.getWhitespace()).isBlank();
                        for (Comment c : space.getComments()) {
                            assertThat(c.getSuffix()).isBlank();
                            if (c instanceof TextComment) {
                                assertThat(((TextComment) c).getText()).doesNotContain("int ", "a = 3");
                            }
                        }
                        return space;
                    }
                }.visit(cu, 0);
            })
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      // not an escape after another backslash
      "/* \\\\u002a\\\\u002f int c; */",
      "// \\\\u000a int c;\n",
      // escapes of other characters, and a path that looks like one
      "/* \\u0041 \\u002f \\u002a C:\\\\users */",
      "// \\u0041 \\u002f\\u002a\n",
      "/** {@code \\u0041} */",
      // a slash that belongs to the start, as in `/*/`
      "/*\\u002f int c; */"
    })
    void escapeThatDoesNotEndComment(String comment) {
        rewriteRun(
          java(
            """
              class Test {
                  COMMENT int a = 1; /* b */ int b = 2;
              }
              """.replace("COMMENT", comment),
            spec -> spec.afterRecipe(cu -> {
                List<Statement> members = cu.getClasses().get(0).getBody().getStatements();
                assertThat(members).hasSize(2);
                assertThat(members.get(0).getComments()).hasSize(1);
                assertThat(members.get(0).getComments().get(0).getMarkers().findFirst(CommentDelimiters.class)).isEmpty();
            })
          )
        );
    }

    @Test
    void escapedDelimitersInStringsAreText() {
        rewriteRun(
          java(
            """
              class Test {
                  String s = "/*\\u002a\\u002f"; // k
                  char c = '\\u002f'; /* k */ char d = '\\u002a'; /* k */
                  String t = "/* k\\u0022; String u = "\\\\"; /* k */
                  String v = "\\u005c"/*"; /* k */
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(cu.getClasses().get(0).getBody().getStatements()).hasSize(6))
          )
        );
    }

    @Test
    void escapedEndOfCommentInEachPlace() {
        rewriteRun(
          java(
            """
              import java.util.*; /* a \\u002a\\u002f
              @SuppressWarnings({"a", /* b \\u002a\\u002f}) /* c \\u002a\\u002f
              abstract class Test<T /* d \\u002a\\u002f> {
                  int[] a = {1, 2, /* e \\u002a\\u002f}, b /* f \\u002a\\u002f [] = new int[2 /* g \\u002a\\u002f] /* h \\u002a\\u002f [];
                  /* i \\u002a\\u002f public /* j \\u002a\\u002f int c(int /* k \\u002a\\u002f ... d /* l \\u002a\\u002f) {
                      for (; /* m \\u002a\\u002f ;) {
                          if (d.length > 1 /* n \\u002a\\u002f) return (/* o \\u002a\\u002f 1);
                          List<String> s = new ArrayList</* p \\u002a\\u002f>(/* q \\u002a\\u002f);
                      }
                  }
                  ; /* r \\u002a\\u002f ; \\u002f*\\u002a\\u002f /*\\u002a/ /*\\u002a\\u002f ;
                  enum E { A, B, /* s \\u002a\\u002f ; /* t \\u002a\\u002f }
              } /* u \\u002a\\u002f
              """
          )
        );
    }
}
