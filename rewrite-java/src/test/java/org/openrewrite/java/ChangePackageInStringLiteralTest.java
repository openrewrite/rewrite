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
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class ChangePackageInStringLiteralTest implements RewriteTest {

    @DocumentExample
    @Test
    void changePackageInLiteral() {
        rewriteRun(
          spec -> spec.recipe(new ChangePackageInStringLiteral("javax.type", "jakarta.type")),
          java(
            """
              class Test {
                  String ref = "javax.type.A";
                  String extendedRef = "there is a type reference here -> javax.type.A <- hopefully it only replaces that";
              }
              """,
            """
              class Test {
                  String ref = "jakarta.type.A";
                  String extendedRef = "there is a type reference here -> jakarta.type.A <- hopefully it only replaces that";
              }
              """
          )
        );
    }

    @Test
    void dotsInPackageNameAreLiteral() {
        rewriteRun(
          spec -> spec.recipe(new ChangePackageInStringLiteral("javax.type", "jakarta.type")),
          java(
            """
              class Test {
                  String ref = "javaxXtype.A";
              }
              """
          )
        );
    }

    @Test
    void onlyWholePackageNames() {
        rewriteRun(
          spec -> spec.recipe(new ChangePackageInStringLiteral("javax.type", "jakarta.type")),
          java(
            """
              class Unchanged {
                  String parent = "org.javax.type.A";
                  String longer = "javax.typeX.A";
                  String hyphenated = "javax.type-api";
                  String hyphenPrefixed = "my-javax.type";
                  String hyphenPrefixedClass = "spring-javax.type.A";
                  String inner = "javax.type$A";
                  String coordinates = "javax.type:type-api:1.0";
              }
              """
          ),
          java(
            """
              class Changed {
                  String pkg = "javax.type";
                  String sentence = "See javax.type.";
                  String list = "javax.type.A,javax.type.B";
              }
              """,
            """
              class Changed {
                  String pkg = "jakarta.type";
                  String sentence = "See jakarta.type.";
                  String list = "jakarta.type.A,jakarta.type.B";
              }
              """
          )
        );
    }

    @Test
    void afterEscape() {
        rewriteRun(
          spec -> spec.recipe(new ChangePackageInStringLiteral("javax.type", "jakarta.type")),
          java(
            """
              class Test {
                  String line = "types:\\njavax.type.A\\tjavax.type.B";
                  String backslash = "C:\\\\njavax.type.A";
                  String unicode = "javax\\u002etype.A";
              }
              """,
            """
              class Test {
                  String line = "types:\\njakarta.type.A\\tjakarta.type.B";
                  String backslash = "C:\\\\njavax.type.A";
                  String unicode = "javax\\u002etype.A";
              }
              """
          )
        );
    }
}
