/*
 * Copyright 2025 the original author or authors.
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
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class ReplaceStringLiteralValueTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new ReplaceStringLiteralValue("apple", "orange"));
    }

    @DocumentExample
    @Test
    void replaceAppleWithOrange() {
        rewriteRun(
          java(
            """
              class Test {
                  String s = "apple";
              }
              """,
            """
              class Test {
                  String s = "orange";
              }
              """
          )
        );
    }
    @Test
    void doNotReplacePineapply() {
        rewriteRun(
          java(
            """
              class Test {
                  // We only match the full String literal value
                  String s = "pineapple";
              }
              """
          )
        );
    }

    @Test
    void escapeNewValue() {
        rewriteRun(
          spec -> spec.recipes(
            new ReplaceStringLiteralValue("apple", "say \"hi\""),
            new ReplaceStringLiteralValue("pear", "C:\\Users"),
            new ReplaceStringLiteralValue("plum", "first\nsecond"),
            new ReplaceStringLiteralValue("grape", "already \\\"escaped\\\" \\u0041")),
          java(
            """
              class Test {
                  String quotes = "apple";
                  String backslash = "pear";
                  String lines = "plum";
                  String escaped = "grape";
              }
              """,
            """
              class Test {
                  String quotes = "say \\"hi\\"";
                  String backslash = "C:\\\\Users";
                  String lines = "first\\nsecond";
                  String escaped = "already \\"escaped\\" \\u0041";
              }
              """
          )
        );
    }
}
