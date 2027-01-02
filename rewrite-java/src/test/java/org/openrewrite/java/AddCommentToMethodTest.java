/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.java;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class AddCommentToMethodTest implements RewriteTest {

    private static final String SHORT_COMMENT = " Short comment to add";
    private static final String LONG_COMMENT = " This is a very long comment to add. The comment uses multiline comments, not single line.";

    @DocumentExample
    @Test
    void addSingleLineComment() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod(SHORT_COMMENT, "foo.Foo bar(..)", false)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  // Short comment to add
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void addLongComment() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod(LONG_COMMENT, "foo.Foo bar(..)", true)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  /* This is a very long comment to add. The comment uses multiline comments, not single line.*/
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void addMultilineComment() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod("\nLine 1\nLine 2\nLine 3\n", "foo.Foo bar(..)", true)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  /*
                  Line 1
                  Line 2
                  Line 3
                  */
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void addMultilineCommentOnSingleLine() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod("\nLine 1\nLine 2\nLine 3\n", "foo.Foo bar(..)", false)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  // Line 1 Line 2 Line 3\s
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void addSingleLineCommentToExistingSingleLineComments() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod(SHORT_COMMENT, "foo.Foo bar(..)", false)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  // Existing single line comment
                  // Another existing single line comment
                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  // Existing single line comment
                  // Another existing single line comment
                  // Short comment to add
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void addSingleLineCommentToExistingMultiLineComment() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod(SHORT_COMMENT, "foo.Foo bar(..)", false)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  /**
                   * Existing multi line
                   * comment
                   */
                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  /**
                   * Existing multi line
                   * comment
                   */
                  // Short comment to add
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void addLongCommentToExistingMultiLineComment() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod(LONG_COMMENT, "foo.Foo bar(..)", true)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  /**
                   * Existing multi line
                   * comment
                   */
                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  /**
                   * Existing multi line
                   * comment
                   */
                  /* This is a very long comment to add. The comment uses multiline comments, not single line.*/
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void addSingleLineCommentAfterBlankLine() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod(SHORT_COMMENT, "foo.Foo bar(..)", false)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  String field;

                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  String field;

                  // Short comment to add
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void addMultilineCommentAfterBlankLine() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod("\nLine 1\nLine 2\n", "foo.Foo bar(..)", true)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  String field;

                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  String field;

                  /*
                  Line 1
                  Line 2
                  */
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void addMultilineCommentOnceWhereIndentationChanges() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod("Line 1\nLine 2", "foo.Foo bar(..)", true)),
          //language=java
          java(
            """
              package foo;
              public class Foo {

               @Deprecated
               public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {

                  /*Line 1
                  Line 2*/
                  @Deprecated
               public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void commentWithEndOfComment() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod("files in a/*/b", "foo.Foo bar(..)", true)),
          //language=java
          java(
            """
              package foo;
              public class Foo {
                  public void bar(String arg) {}
              }
              """,
            """
              package foo;
              public class Foo {
                  /*files in a/* /b*/
                  public void bar(String arg) {}
              }
              """
          )
        );
    }

    @Test
    void closingTagInComment() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod(" all of a/**//b ", "foo.Foo bar()", true)),
          java(
            """
              package foo;

              class Foo {
                  void bar() {}
              }
              """,
            """
              package foo;

              class Foo {
                  /* all of a/** //b */
                  void bar() {}
              }
              """
          )
        );
    }

    @Test
    void backslashBeforeU() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethod(" see C:\\users", "foo.Foo bar()", false)),
          java(
            """
              package foo;

              class Foo {
                  void bar() {}
              }
              """,
            """
              package foo;

              class Foo {
                  // see C:\\\\users
                  void bar() {}
              }
              """
          )
        );
    }
}
