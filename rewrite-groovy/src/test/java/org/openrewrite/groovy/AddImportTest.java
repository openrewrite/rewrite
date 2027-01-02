/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.groovy;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.AddImport;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.groovy.Assertions.groovy;
import static org.openrewrite.test.RewriteTest.toRecipe;

class AddImportTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(toRecipe(() -> new AddImport<>("java.util.concurrent.TimeUnit", null, false)));
    }

    @Test
    void beforeFirstStatement() {
        rewriteRun(
          groovy(
            """
              def x = 1
              """,
            """
              import java.util.concurrent.TimeUnit

              def x = 1
              """
          )
        );
    }

    @Test
    void commentStaysAtTheTop() {
        rewriteRun(
          groovy(
            """
              // license

              /** documentation */
              def f() {
              }
              """,
            """
              // license

              import java.util.concurrent.TimeUnit

              /** documentation */
              def f() {
              }
              """
          )
        );
    }

    @Test
    void afterShebang() {
        rewriteRun(
          groovy(
            """
              #!/usr/bin/env groovy
              println 1
              """,
            """
              #!/usr/bin/env groovy
              import java.util.concurrent.TimeUnit

              println 1
              """
          )
        );
    }

    @Test
    void afterShebangAndBeforeClass() {
        rewriteRun(
          groovy(
            """
              #!/usr/bin/env groovy
              class A {
              }
              """,
            """
              #!/usr/bin/env groovy
              import java.util.concurrent.TimeUnit

              class A {
              }
              """
          )
        );
    }

    @Test
    void windowsLineEndings() {
        rewriteRun(
          groovy(
            "x = 1\r\ny = 2\r\n",
            "import java.util.concurrent.TimeUnit\r\n\r\nx = 1\r\ny = 2\r\n"
          )
        );
    }
}
