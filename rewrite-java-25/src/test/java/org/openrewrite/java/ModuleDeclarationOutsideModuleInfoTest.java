/*
 * Copyright 2027 the original author or authors.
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
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static org.openrewrite.java.Assertions.java;

/**
 * Source sets such as jhipster/prettier-java's test fixtures hold module declarations in files
 * not named module-info.java. The other sources in the batch must still parse with types.
 */
class ModuleDeclarationOutsideModuleInfoTest implements RewriteTest {

    @Test
    void classBesideModuleDeclarationsOutsideModuleInfo() {
        rewriteRun(
          spec -> spec
            .parser(JavaParser.fromJavaVersion().classpath("junit-jupiter-api"))
            // the parser does not model module declarations, and keeps their source as whitespace
            .typeValidationOptions(TypeValidation.all().allowNonWhitespaceInWhitespace(true)),
          java(
            """
              module a {
                requires java.base;
              }
              """,
            spec -> spec.path("modules/_input.java")
          ),
          java(
            """
              open module b {
                requires java.base;
              }
              """,
            spec -> spec.path("modules/_output.java")
          ),
          java(
            """
              import org.junit.jupiter.api.Test;

              class A {
                  @Test
                  void test() {
                  }

                  int yieldValue(int i) {
                      return switch (i) {
                          case 1 -> 1;
                          default -> {
                              yield 2;
                          }
                      };
                  }
              }
              """,
            spec -> spec.path("yield/_input.java")
          )
        );
    }
}
