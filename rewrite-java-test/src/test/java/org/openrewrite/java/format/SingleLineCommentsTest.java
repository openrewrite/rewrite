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
package org.openrewrite.java.format;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class SingleLineCommentsTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new SingleLineComments());
    }

    @DocumentExample
    @Test
    void startsWithWhitespace() {
        rewriteRun(
          java(
            """
              //hi
              class Test {
              }
              """,
            """
              // hi
              class Test {
              }
              """
          )
        );
    }

    @Test
    void annotationsOnBrackets() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.*;

              @Target(ElementType.TYPE_USE)
              @interface A {
                  String value();
              }

              class Test {
                  Object o = new int @A("//a")
                      [2]; //b
                  int i @A("//a") [];
                  int m() @A("//a") [] {
                      return null;
                  }
              }
              """,
            """
              import java.lang.annotation.*;

              @Target(ElementType.TYPE_USE)
              @interface A {
                  String value();
              }

              class Test {
                  Object o = new int @A("//a")
                      [2]; // b
                  int i @A("//a") [];
                  int m() @A("//a") [] {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void emptyCommentLineDoesNotGetTrailingBlank() {
        rewriteRun(
          java(
            """
              // Copyright
              //
              // Some long license text
              """
          )
        );
    }

    @Test
    void keepMarkdownDocumentationComments() {
        rewriteRun(
          java(
            """
              /// Old.
              /// @deprecated use B
              class Test {
                  //hi
                  int a;
              }
              """,
            """
              /// Old.
              /// @deprecated use B
              class Test {
                  // hi
                  int a;
              }
              """
          )
        );
    }

    @Test
    void codeAfterEscapedEndOfComment() {
        rewriteRun(
          java(
            """
              class Test {
                  int i = 1 /*\\u002a\\u002f + 2; String s = "//k"; /* a */
                  //b \\u000a String t = "//k";
              }
              """,
            """
              class Test {
                  int i = 1 /*\\u002a\\u002f + 2; String s = "//k"; /* a */
                  // b \\u000a String t = "//k";
              }
              """
          )
        );
    }
}
