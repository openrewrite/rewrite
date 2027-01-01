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
 * not named module-info.java. javac then leaves the module of every compilation unit in the batch
 * unset, and the parser must not depend on it.
 */
class ModuleDeclarationOutsideModuleInfoTest implements RewriteTest {

    @Test
    void classBesideModuleDeclarationsOutsideModuleInfo() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.none()),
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
              class A {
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
