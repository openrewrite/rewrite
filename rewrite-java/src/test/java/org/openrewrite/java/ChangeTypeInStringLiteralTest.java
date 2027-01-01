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

class ChangeTypeInStringLiteralTest implements RewriteTest {

    @DocumentExample
    @Test
    void changeTypeInLiteral() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTypeInStringLiteral("javax.type.A", "jakarta.type.B")),
          java(
            """
              class Test {
                  String ref = "javax.type.A";
                  String refNested = "javax.type.other.A";
                  String extendedRef = "there is a type reference here -> javax.type.A <- hopefully it only replaces that";
              }
              """,
            """
              class Test {
                  String ref = "jakarta.type.B";
                  String refNested = "javax.type.other.A";
                  String extendedRef = "there is a type reference here -> jakarta.type.B <- hopefully it only replaces that";
              }
              """
          )
        );
    }

    @Test
    void onlyWholeTypeNames() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTypeInStringLiteral("javax.type.A", "jakarta.type.B")),
          java(
            """
              class Test {
                  String path = "javax/type/A";
                  String longer = "org.javax.type.A";
                  String other = "javax.type.AB";
              }
              """
          )
        );
    }

    @Test
    void nestedTypes() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeTypeInStringLiteral("javax.type.A$Nested", "jakarta.type.B$Nested"),
            new ChangeTypeInStringLiteral("javax.type.C", "jakarta.type.C")),
          java(
            """
              class Test {
                  String nested = "javax.type.A$Nested";
                  String outer = "javax.type.C$Nested";
                  String member = "javax.type.C.method";
              }
              """,
            """
              class Test {
                  String nested = "jakarta.type.B$Nested";
                  String outer = "jakarta.type.C$Nested";
                  String member = "jakarta.type.C.method";
              }
              """
          )
        );
    }

    @Test
    void afterEscape() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTypeInStringLiteral("javax.type.A", "jakarta.type.B")),
          java(
            """
              class Test {
                  String line = "type:\\njavax.type.A";
                  String backslash = "C:\\\\njavax.type.A";
              }
              """,
            """
              class Test {
                  String line = "type:\\njakarta.type.B";
                  String backslash = "C:\\\\njavax.type.A";
              }
              """
          )
        );
    }
}
